def call(Map config = [:]) {

  // ── Parámetros de la librería ──────────────────────────────────────────
  def appName       = config.appName       ?: error('appName es obligatorio')
  def dockerName    = config.dockerName    ?: appName
  def sonarKey      = config.sonarKey      ?: appName
  def containerName = config.containerName ?: appName

  pipeline {
    agent { label 'maven' }

    options {
      timestamps()
      disableConcurrentBuilds()
    }

    environment {
      MAVEN_SETTINGS        = "${WORKSPACE}/jenkins-settings.xml"
      NEXUS_DOCKER_REGISTRY = "localhost:8082"
      DOCKER_IMAGE_NAME     = "${dockerName}"
      CONTAINER_NAME        = "${containerName}"
      DEPLOY_BASE           = "/deploy"
      APP_NAME              = "${appName}"
    }

    parameters {
      choice(
        name: 'ENV',
        choices: ['desa', 'pre', 'pro'],
        description: 'Entorno de despliegue'
      )
      choice(
        name: 'MAVEN_GOAL',
        choices: ['clean package', 'clean install', 'clean deploy'],
        description: 'Objetivo Maven'
      )
      booleanParam(
        name: 'SKIP_TESTS',
        defaultValue: true,
        description: 'Saltar tests'
      )
      booleanParam(
        name: 'DEPLOY',
        defaultValue: true,
        description: 'Desplegar con docker compose'
      )
    }

    stages {

      // ── 1. Checkout ─────────────────────────────────────────────────────
      stage('Checkout') {
        steps {
          checkout scm
        }
      }

      // ── 2. Settings XML para Maven/Nexus ────────────────────────────────
      stage('Preparar settings.xml') {
        steps {
          withCredentials([usernamePassword(
            credentialsId: 'nexus-credentials',
            usernameVariable: 'NEXUS_USER',
            passwordVariable: 'NEXUS_PASS'
          )]) {
            sh '''#!/bin/sh
              set -e
              cat > "$MAVEN_SETTINGS" <<EOF
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0
                              https://maven.apache.org/xsd/settings-1.0.0.xsd">
  <servers>
    <server>
      <id>nexus-releases</id>
      <username>$NEXUS_USER</username>
      <password>$NEXUS_PASS</password>
    </server>
    <server>
      <id>nexus-snapshots</id>
      <username>$NEXUS_USER</username>
      <password>$NEXUS_PASS</password>
    </server>
  </servers>
</settings>
EOF
            '''
          }
        }
      }

      // ── 3. Build Maven ──────────────────────────────────────────────────
      stage('Build (Maven)') {
       steps {
         script {
           def skipTests  = params.SKIP_TESTS  != null ? params.SKIP_TESTS  : true
           def mavenGoal  = params.MAVEN_GOAL  != null ? params.MAVEN_GOAL  : 'clean package'
           sh """#!/bin/bash
             set -e
             mvn -s "\${MAVEN_SETTINGS}" \
                 -DskipTests=${skipTests} \
                 ${mavenGoal}
             test -f target/app.jar
             ls -lh target/app.jar
         """
          }
        }
      }

      // ── 4. SonarQube ────────────────────────────────────────────────────
      stage('SonarQube analysis') {
        options { timeout(time: 10, unit: 'MINUTES') }
        steps {
           script {
            def skipTests = params.SKIP_TESTS != null ? params.SKIP_TESTS : true
            withCredentials([string(
            credentialsId: 'Token-sonar',
            variable: 'SONAR_TOKEN'
          )]) {
            sh """#!/bin/bash
              set -e
              mvn -s "\${MAVEN_SETTINGS}" \\
                  -DskipTests=\${params.SKIP_TESTS} \\
                  sonar:sonar \\
                  -Dsonar.host.url=http://sonarqube:9000 \\
                  -Dsonar.token=\$SONAR_TOKEN \\
                  -Dsonar.projectKey=${sonarKey} \\
                  -Dsonar.projectName=${sonarKey}
            """
             }

          }

        }
      }

      // ── 5. Build imagen Docker ──────────────────────────────────────────
      stage('Build image (Docker)') {
        steps {
          script {
            env.GIT_SHA      = sh(
              script: "git rev-parse --short HEAD",
              returnStdout: true
            ).trim()
            env.IMAGE_SHA    = "${env.NEXUS_DOCKER_REGISTRY}/${env.DOCKER_IMAGE_NAME}:${env.GIT_SHA}"
            env.IMAGE_ENV    = "${env.NEXUS_DOCKER_REGISTRY}/${env.DOCKER_IMAGE_NAME}:${params.ENV}"
            env.IMAGE_LATEST = "${env.NEXUS_DOCKER_REGISTRY}/${env.DOCKER_IMAGE_NAME}:latest"
          }
          sh '''
            set -e
            docker build -t "${DOCKER_IMAGE_NAME}:build" .
            docker tag "${DOCKER_IMAGE_NAME}:build" "${IMAGE_SHA}"
            docker tag "${DOCKER_IMAGE_NAME}:build" "${IMAGE_ENV}"
            docker tag "${DOCKER_IMAGE_NAME}:build" "${IMAGE_LATEST}"
          '''
        }
      }

      // ── 6. Push a Nexus ─────────────────────────────────────────────────
      stage('Push image to Nexus') {
        steps {
          withCredentials([usernamePassword(
            credentialsId: 'nexus-credentials',
            usernameVariable: 'NEXUS_USER',
            passwordVariable: 'NEXUS_PASS'
          )]) {
            sh '''#!/bin/sh
              set -e
              export DOCKER_CONFIG="$(mktemp -d)"
              trap 'rm -rf "$DOCKER_CONFIG"' EXIT
              echo "$NEXUS_PASS" | docker login "${NEXUS_DOCKER_REGISTRY}" \
                -u "$NEXUS_USER" --password-stdin
              docker push "${IMAGE_SHA}"
              docker push "${IMAGE_ENV}"
              docker push "${IMAGE_LATEST}"
              docker logout "${NEXUS_DOCKER_REGISTRY}" || true
            '''
          }
        }
      }

      // ── 7. Deploy docker compose ────────────────────────────────────────
      stage('Deploy (docker compose)') {
        when { expression { return params.DEPLOY } }
        steps {
          withCredentials([usernamePassword(
            credentialsId: 'nexus-credentials',
            usernameVariable: 'NEXUS_USER',
            passwordVariable: 'NEXUS_PASS'
          )]) {
            sh '''#!/bin/sh
              set -e
              export DOCKER_CONFIG="$(mktemp -d)"
              trap 'rm -rf "$DOCKER_CONFIG"' EXIT

              echo "$NEXUS_PASS" | docker login "${NEXUS_DOCKER_REGISTRY}" \
                -u "$NEXUS_USER" --password-stdin

              DEPLOY_DIR="${DEPLOY_BASE}/${APP_NAME}/${ENV}"
              test -d "${DEPLOY_DIR}" || {
                echo "ERROR: no existe ${DEPLOY_DIR}"
                exit 1
              }

              cd "${DEPLOY_DIR}"
              export APP_IMAGE="${IMAGE_SHA}"
              echo "Deploy APP=${APP_NAME} ENV=${ENV} IMAGE=${APP_IMAGE}"
              docker compose pull
              docker compose up -d --force-recreate
              docker compose ps

              docker logout "${NEXUS_DOCKER_REGISTRY}" || true
            '''
          }
        }
      }

      // ── 8. Smoke test ───────────────────────────────────────────────────
      stage('Smoke test') {
        steps {
          sh '''
            set -e
            APP_CTN="${CONTAINER_NAME}-${ENV}"
            echo "Smoke test → contenedor esperado: ${APP_CTN}"

            # Espera hasta 60s a que el contenedor aparezca en docker ps
            for i in $(seq 1 30); do
              docker ps --format '{{.Names}}' | grep -qx "${APP_CTN}" && break
              echo "Esperando contenedor... ${i}/30"
              sleep 2
            done

            # Espera hasta 60s a que /hello responda
            for i in $(seq 1 30); do
              if docker exec "${APP_CTN}" sh -lc \
                'wget -qO- http://localhost:8080/hello >/dev/null 2>&1'; then
                echo "✔ OK: /hello respondió"
                docker exec "${APP_CTN}" sh -lc \
                  'wget -qO- http://localhost:8080/hello | head -n 5'
                exit 0
              fi
              echo "Esperando /hello... ${i}/30"
              sleep 2
            done

            echo "ERROR: ${APP_CTN} no respondió a tiempo"
            exit 1
          '''
        }
      }

    }

    // ── Post ───────────────────────────────────────────────────────────────
    post {
      always {
        echo "Pipeline [${appName}] → ${currentBuild.currentResult}"
        sh 'docker image prune -f >/dev/null 2>&1 || true'
      }
    }
  }
}
