// sbom-lib is configured as Global Trusted Pipeline Library on the in-house Jenkins.
@Library('sbom-lib@1.0.0') import groovy.transform.Field

// Single source for the chooseProfile choices: used by the parameters block and by refreshParameters().
@Field List<String> PROFILES = ['full', 'full-netpols', 'full-secrets', 'full-external-vault', 'operator-full-external-vault-approle', 'minimal', 'all-profiles', 'full-prefix', 'content-examples', 'operator-full', 'operator-mandants']

pipeline {
    agent {
        label 'high-cpu'
    }

    triggers {
        cron(env.BRANCH_NAME == 'develop' ? '0 19 * * 5' : '')
    }

    options {
        buildDiscarder(logRotator(numToKeepStr: '20'))
        timestamps()
        timeout(time: 120, unit: 'MINUTES')
    }

    parameters {
        booleanParam(defaultValue: false, name: 'forcePushImage', description: 'Pushes the image with the current git commit as tag, even when it is on a branch')
        booleanParam(defaultValue: false, name: 'noCache', description: 'Builds the docker image without cache')
        choice(name: 'chooseProfile', choices: PROFILES, description: 'Starts GOP with given profile only and execute tests which belongs to profile.')
        booleanParam(defaultValue: false, name: 'performRelease', description: 'Creates a GitHub Release: tags HEAD, publishes SBOM assets to the release and pushes the image to GHCR. Outside the main branch, hover over the Resolve tag stage in the stage view and click Confirm within 5 minutes, otherwise the build is aborted.')
        string(defaultValue: '', name: 'releaseVersion', description: 'Version to release, schema x.y.z. Leave empty to use the suggested next patch version. Only used when performRelease is checked.')
        string(defaultValue: '', name: 'helmChartVersion', description: 'Version of the gop-helm chart that ships the release, schema x.y.z. Leave empty to increment the patch version of the chart. Only used when performRelease is checked.')
        booleanParam(defaultValue: false, name: 'skipIntegrationTests', description: 'Skips the integration tests stage')
    }

    environment {
        BUILD_USER = sh(script: 'id -u', returnStdout: true).trim()
        BUILD_GROUP = sh(script: 'getent group docker | cut -d: -f3', returnStdout: true).trim()
        DOCKER_REGISTRY_BASE_URL = 'ghcr.io'
        GITHUB_REPOSITORY = sh(script: "git remote get-url origin | sed -E 's#^(git@github.com:|https://github.com/)##; s#[.]git\$##'", returnStdout: true).trim()
        DOCKER_IMAGE_NAME = "${env.GITHUB_REPOSITORY}"
        MAVEN_IMAGE = 'maven:3-eclipse-temurin-25'
        GRYPE_IMAGE = 'anchore/grype:v0.109.1'
        SYFT_IMAGE = 'anchore/syft:v1.42.2'
        ORAS_IMAGE = 'ghcr.io/oras-project/oras:v1.3.4'
        GOLANG_IMAGE = 'golang:1.25-alpine'
        SHORT_SHA = sh(script: 'git rev-parse --short=8 HEAD', returnStdout: true).trim()
        BUILD_DATE = sh(script: 'date --rfc-3339 ns', returnStdout: true).trim()
        K3D_CLUSTER_NAME = "k3d-gop-cluster-${env.BUILD_ID}"
        FULL_IMAGE_TAG = "${env.DOCKER_REGISTRY_BASE_URL}/${env.DOCKER_IMAGE_NAME}:${env.SHORT_SHA}"
        // Shared docker args for integration tests
        INTEGRATION_TEST_DOCKER_ARGS = "-e KUBECONFIG=${env.WORKSPACE}/.kubeconfig.yaml -v maven-cache:/root/.m2 -v /var/run/docker.sock:/var/run/docker.sock -u :${env.BUILD_GROUP} --network=host --entrypoint ''"
    }

    stages {

        stage('Resolve tag') {
            steps {
                script {
                    def latestTag
                    withCredentials([usernamePassword(
                            credentialsId: 'cesmarvin',
                            usernameVariable: 'SCM_USERNAME',
                            passwordVariable: 'SCM_TOKEN'
                    )]) {
                        sh "git -c credential.helper='!f() { echo username=\$SCM_USERNAME; echo password=\$SCM_TOKEN; }; f' fetch --tags"
                        // Ask the remote directly, so the result does not depend on the state of the local checkout.
                        latestTag = sh(script: "git -c credential.helper='!f() { echo username=\$SCM_USERNAME; echo password=\$SCM_TOKEN; }; f' ls-remote --tags --refs origin | sed 's#.*refs/tags/##' | grep -E '^[0-9]+\\.[0-9]+\\.[0-9]+\$' | sort -t. -k1,1n -k2,2n -k3,3n | tail -1", returnStdout: true).trim()
                    }
                    def suggestedNext = nextPatchVersion(latestTag)

                    refreshParameters(latestTag)

                    if (params.performRelease) {
                        env.TAG_NAME = params.releaseVersion?.trim() ?: suggestedNext
                        if (!(env.TAG_NAME ==~ "^\\d+\\.\\d+\\.\\d+\$")) {
                            error("Release version '${env.TAG_NAME}' must match schema x.y.z")
                        }
                        // Empty means the 'Update Helm Chart' stage increments the patch version of the chart.
                        env.HELM_CHART_VERSION = params.helmChartVersion?.trim() ?: ''
                        if (env.HELM_CHART_VERSION && !(env.HELM_CHART_VERSION ==~ "^\\d+\\.\\d+\\.\\d+\$")) {
                            error("Helm chart version '${env.HELM_CHART_VERSION}' must match schema x.y.z")
                        }
                        // A released chart version cannot be tagged again, so the chart PR could never be published.
                        if (env.HELM_CHART_VERSION && sh(script: "git ls-remote --tags --refs https://github.com/cloudogu/gop-helm.git 'refs/tags/${env.HELM_CHART_VERSION}'", returnStdout: true).trim()) {
                            error("Helm chart version '${env.HELM_CHART_VERSION}' is already released in gop-helm - choose an unused version.")
                        }
                        // Check the remote: a local tag left over from an aborted release build in a reused workspace must not block a retry.
                        withCredentials([usernamePassword(
                                credentialsId: 'cesmarvin',
                                usernameVariable: 'SCM_USERNAME',
                                passwordVariable: 'SCM_TOKEN'
                        )]) {
                            if (sh(script: "git -c credential.helper='!f() { echo username=\$SCM_USERNAME; echo password=\$SCM_TOKEN; }; f' ls-remote --tags --refs origin 'refs/tags/${env.TAG_NAME}'", returnStdout: true).trim()) {
                                error("Tag ${env.TAG_NAME} already exists - aborting release build.")
                            }
                        }
                        if (env.BRANCH_NAME != 'main') {
                            timeout(time: 5, unit: 'MINUTES') {
                                input message: "WARNING: Release ${env.TAG_NAME} would be created from branch '${env.BRANCH_NAME}', not 'main'. Continue?",
                                        ok: 'Release from non-main branch'
                            }
                        }
                        // Tag locally before packaging: the Dockerfile copies .git and the version output embeds git.tags.
                        // The tag is pushed in 'Publish Release', after image, SBOM and OCI attachment exist.
                        signTag(env.TAG_NAME)
                        echo "Releasing version: ${env.TAG_NAME}"
                    } else {
                        // Several tags can point at HEAD, but only one may become TAG_NAME:
                        // - grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' keeps only release versions x.y.z (e.g. 0.22.3), no other tag names
                        // - sort -V sorts by version number (0.10.0 is higher than 0.9.0)
                        // - tail -1 takes the highest one; the result is empty if there is no release tag
                        env.TAG_NAME = sh(returnStdout: true, script: "git --no-pager tag --points-at HEAD | grep -E '^[0-9]+\\.[0-9]+\\.[0-9]+\$' | sort -V | tail -1").trim()
                        echo "Resolved tag: ${env.TAG_NAME ?: 'none'}"
                    }
                }
            }
        }

        stage('Build') {

            parallel {

                stage("Test & SonarScanner") {
                    agent {
                        docker {
                            image "${env.MAVEN_IMAGE}"
                            args "-e HOME=${env.WORKSPACE}/.maven-home"
                            reuseNode true
                        }
                    }
                    steps {
                        withSonarQubeEnv('ces-sonar') {
                            sh '''
                                mkdir -p "$WORKSPACE/.maven-home/.m2/repository"

                                # PR jobs compare against their actual target; other work branches use develop.
                                reference_branch=''
                                if [ -n "${CHANGE_ID:-}" ]; then
                                    : "${CHANGE_TARGET:?PR builds require CHANGE_TARGET}"
                                    reference_branch="$CHANGE_TARGET"
                                elif [ "$BRANCH_NAME" != "develop" ] && [ "$BRANCH_NAME" != "main" ]; then
                                    reference_branch='develop'
                                fi

                                set --
                                if [ -n "$reference_branch" ]; then
                                    git fetch --no-tags origin \
                                        "+refs/heads/$reference_branch:refs/remotes/origin/$reference_branch"
                                    git rev-parse --verify "refs/remotes/origin/$reference_branch"
                                    set -- "-Dsonar.newCode.referenceBranch=$reference_branch"
                                fi

                                mvn -B \
                                    -Dmaven.repo.local="$WORKSPACE/.maven-home/.m2/repository" \
                                    clean verify sonar:sonar \
                                    -Dsonar.projectKey=gitops-playground \
                                    -Dsonar.branch.name="$BRANCH_NAME" \
                                    "$@"
                            '''
                        }
                    }
                    post {
                        always {
                            junit testResults: '**/target/surefire-reports/TEST-*.xml'
                        }
                    }
                }

                stage("Build Image") {
                    steps {
                        script {
                            def buildArgs = (params.noCache ? "--no-cache " : "") +
                                    "--build-arg BUILD_DATE='${env.BUILD_DATE}' " +
                                    "--build-arg VCS_REF='${env.GIT_COMMIT}' "
                            docker.build(env.FULL_IMAGE_TAG, "${buildArgs} .")
                        }
                    }
                }
            }
        }

        stage('Quality Gate') {
            steps {
                timeout(time: 30, unit: 'MINUTES') {
                    waitForQualityGate abortPipeline: true
                }
            }
        }

        stage('Security & Integration') {

            parallel {

                stage('SBOM & Vulnerability Scan') {
                    steps {
                        script {
                            sbomGenerate(source: env.FULL_IMAGE_TAG, name: sbomName(),
                                    syftImage: env.SYFT_IMAGE, grypeImage: env.GRYPE_IMAGE)
                        }
                    }
                }

                stage('Integration tests') {
                    when {
                        expression { return !params.skipIntegrationTests }
                    }
                    steps {
                        script {
                            def profiles = []

                            if (isTriggeredByTimer()
                                    || params.chooseProfile == 'all-profiles'
                                    || (env.BRANCH_NAME == 'main' && !isTriggeredByUser())) {
                                profiles = PROFILES - ['all-profiles', 'full-netpols', 'operator-full-external-vault']
                            } else if (env.BRANCH_NAME == 'develop') {
                                profiles = ['full-prefix', 'operator-mandants', 'operator-full']
                            } else {
                                profiles = [params.chooseProfile]
                            }

                            def dumpKubernetesDebugInfo = { profile ->
                                def dumpDir = "target/k8s-debug/${profile}"

                                docker.image("${env.GOLANG_IMAGE}").inside(env.INTEGRATION_TEST_DOCKER_ARGS) {
                                    sh(script: """
                                        set +e
                                        apk add --no-cache kubectl
                                        mkdir -p '${dumpDir}'
                                        export KUBECONFIG='${env.WORKSPACE}/.kubeconfig.yaml'

                                        kubectl cluster-info > '${dumpDir}/cluster-info.txt' 2>&1
                                        kubectl get nodes -o wide > '${dumpDir}/nodes.txt' 2>&1
                                        kubectl get namespaces -o wide > '${dumpDir}/namespaces.txt' 2>&1
                                        kubectl get pods -A -o wide > '${dumpDir}/pods.txt' 2>&1
                                        kubectl get events -A --sort-by=.lastTimestamp > '${dumpDir}/events.txt' 2>&1
                                        kubectl get pvc,pv -A -o wide > '${dumpDir}/volumes.txt' 2>&1
                                        kubectl get ingress -A -o wide > '${dumpDir}/ingress.txt' 2>&1
                                        kubectl get networkpolicy -A -o yaml > '${dumpDir}/network-policies.yaml' 2>&1
                                        kubectl describe all -A > '${dumpDir}/describe-all.txt' 2>&1

                                        : > '${dumpDir}/container-logs.txt'
                                        kubectl get pods -A --no-headers \\
                                          -o custom-columns=NAMESPACE:.metadata.namespace,NAME:.metadata.name |
                                        while read -r namespace pod; do
                                          echo "===== \${namespace}/\${pod} current =====" >> '${dumpDir}/container-logs.txt'
                                          kubectl logs -n "\${namespace}" "\${pod}" --all-containers=true --tail=200 --prefix=true >> '${dumpDir}/container-logs.txt' 2>&1

                                          echo >> '${dumpDir}/container-logs.txt'
                                          echo "===== \${namespace}/\${pod} previous =====" >> '${dumpDir}/container-logs.txt'
                                          kubectl logs -n "\${namespace}" "\${pod}" --all-containers=true --previous --tail=200 --prefix=true >> '${dumpDir}/container-logs.txt' 2>&1
                                          echo >> '${dumpDir}/container-logs.txt'
                                        done

                                        chown -R ${env.BUILD_USER}:${env.BUILD_GROUP} target
                                    """, returnStatus: true)
                                }

                                archiveArtifacts artifacts: "${dumpDir}/**", allowEmptyArchive: true
                            }

                            def withK3dCluster = { profile, body ->
                                try {
                                    sh "yes | KUBECONFIG=${env.WORKSPACE}/.kubeconfig.yaml ./scripts/init-cluster.sh --cluster-name=${env.K3D_CLUSTER_NAME}"
                                    body()
                                } catch (Throwable t) {
                                    dumpKubernetesDebugInfo(profile)
                                    throw t
                                } finally {
                                    sh "KUBECONFIG=${env.WORKSPACE}/.kubeconfig.yaml $HOME/.local/bin/k3d cluster delete ${env.K3D_CLUSTER_NAME}"
                                }
                            }

                            def createNetworkPolicyIntegrationConfig = {
                                def configFile = 'target/integration-test-config/network-policy.yaml'
                                sh 'mkdir -p target/integration-test-config'
                                writeFile file: configFile, text: """application:
  networkPolicies:
    bootstrapCidrs:
      # Test-only: the GOP container uses host networking and the source address depends on the CI runner network setup.
      - 0.0.0.0/0
    registryAccessCidrs:
      # Test-only: k3d/Docker NAT rewrites the registry source address.
      - 0.0.0.0/0
"""
                                return configFile
                            }

                            def createExternalVaultIntegrationConfig = { vaultServer ->
                                def configFile = 'target/integration-test-config/external-vault.yaml'
                                sh 'mkdir -p target/integration-test-config'
                                writeFile file: configFile, text: """features:
  secrets:
    externalSecrets:
      vault:
        server: \"${vaultServer}\"
"""
                                return configFile
                            }

                            profiles.each { profile ->
                                withK3dCluster(profile) {
                                    def externalVaultContainer = null
                                    try {
                                        def additionalArguments = ''

                                        if (profile == 'full-secrets') {
                                            docker.image("${env.GOLANG_IMAGE}").inside(env.INTEGRATION_TEST_DOCKER_ARGS) {
                                                sh '''
                                                    apk add --no-cache kubectl
                                                    kubectl create namespace gop-job --dry-run=client -o yaml | kubectl apply -f -
                                                    kubectl apply -f ./scripts/dev/secrets/gop-secrets.yaml
                                                '''
                                            }
                                        }

                                        if (profile == 'full-external-vault' || profile == 'operator-full-external-vault' || profile == 'operator-full-external-vault-approle') {
                                            externalVaultContainer = "external-vault-${env.BUILD_ID}"
                                            def vaultSetupScript = profile == 'operator-full-external-vault-approle'
                                                    ? 'prepare-test-vault-approle.sh'
                                                    : 'prepare-test-vault.sh'
                                            def externalVaultServer
                                            docker.image("${env.GOLANG_IMAGE}").inside(env.INTEGRATION_TEST_DOCKER_ARGS) {
                                                sh 'apk add --no-cache bash kubectl docker-cli'
                                                externalVaultServer = sh(
                                                    script: "./scripts/dev/external-vault/${vaultSetupScript} --container-name=${externalVaultContainer} --host-port=0",
                                                    returnStdout: true
                                                ).trim()
                                            }
                                            additionalArguments = " --config-file=${createExternalVaultIntegrationConfig(externalVaultServer)}"
                                        }

                                        if (profile.startsWith('operator')) {
                                            docker.image("${env.GOLANG_IMAGE}").inside(env.INTEGRATION_TEST_DOCKER_ARGS) {
                                                sh 'apk add --no-cache make bash curl git kubectl && make install-operator'
                                            }
                                        }

                                        if (profile == 'full-netpols') {
                                            additionalArguments = " --config-file=${createNetworkPolicyIntegrationConfig()} -x"
                                        }

                                        docker.image("${env.FULL_IMAGE_TAG}").inside(env.INTEGRATION_TEST_DOCKER_ARGS) {
                                            sh "java -jar /app/gitops-playground.jar --profile=${profile}${additionalArguments}"
                                        }
                                        docker.image("${env.MAVEN_IMAGE}").inside(env.INTEGRATION_TEST_DOCKER_ARGS) {
                                            try {
                                                sh "mvn -B failsafe:integration-test failsafe:verify -Dmicronaut.environments=${profile} -Dsurefire.reportNameSuffix=${profile} -DfailIfNoTests=true"
                                            } finally {
                                                sh '[ ! -e target ] || chown -R $BUILD_USER:$BUILD_GROUP target'
                                            }
                                        }
                                    } finally {
                                        if (externalVaultContainer != null) {
                                            sh "docker rm -f ${externalVaultContainer} >/dev/null 2>&1 || true"
                                        }
                                    }
                                }

                            }
                        }
                    }
                    post {
                        always {
                            junit testResults: "**/target/failsafe-reports/TEST-*.xml",
                                    allowEmptyResults: true
                        }
                    }
                }
            }
        }

        stage('Create Draft Release') {
            when {
                expression { return params.performRelease }
            }
            steps {
                script {
                    withCredentials([usernamePassword(
                            credentialsId: 'cesmarvin-ghcr',
                            usernameVariable: 'GH_USERNAME',
                            passwordVariable: 'GH_TOKEN'
                    )]) {
                        docker.image(env.GOLANG_IMAGE).inside("--entrypoint '' -u 0:0") {
                            // The tag is not pushed yet, so a draft is not bound to it. The tag is pushed in 'Publish Release'.
                            // A draft left over from an aborted release build is removed, so a retry with the same version works.
                            sh '''
                                apk add --no-cache github-cli
                                if [ "$(gh release view "$TAG_NAME" --repo "$GITHUB_REPOSITORY" --json isDraft -q .isDraft 2>/dev/null)" = "true" ]; then
                                    gh release delete "$TAG_NAME" --repo "$GITHUB_REPOSITORY" --yes
                                fi
                                gh release create "$TAG_NAME" \
                                    --repo "$GITHUB_REPOSITORY" \
                                    --target "$GIT_COMMIT" \
                                    --title "$TAG_NAME" \
                                    --generate-notes \
                                    --draft
                            '''
                        }
                    }
                }
            }
        }

        stage('Push Image') {
            when {
                anyOf {
                    branch 'main'
                    branch 'develop'
                    buildingTag()
                    expression { return env.TAG_NAME }
                    expression { return params.forcePushImage }
                }
                not {
                    triggeredBy 'TimerTrigger'
                }
            }
            steps {
                script {
                    def image = docker.image(env.FULL_IMAGE_TAG)

                    docker.withRegistry("https://${DOCKER_REGISTRY_BASE_URL}", 'cesmarvin-ghcr') {

                        currentBuild.description = "Image: ${env.FULL_IMAGE_TAG}"
                        image.push()

                        if (env.TAG_NAME) {
                            // 'latest' is pushed in 'Publish Release', once the release is complete.
                            image.push(env.TAG_NAME)
                            currentBuild.description += "\nRelease: ${env.TAG_NAME}"
                        }
                    }
                }
            }
        }

        stage('Publish Release') {
            when {
                expression { return params.performRelease }
            }
            steps {
                script {
                    withCredentials([usernamePassword(
                            credentialsId: 'cesmarvin-ghcr',
                            usernameVariable: 'GH_USERNAME',
                            passwordVariable: 'GH_TOKEN'
                    )]) {
                        def asset = "${sbomName()}.cdx.json"
                        // Signed on the agent, where gpg is available (see signTag).
                        sbomSign(file: asset, credentialsId: 'cesmarvin_signing_gpg_privkey')
                        sbomPublish(file: asset, repository: env.GITHUB_REPOSITORY, tag: env.TAG_NAME, credentialsId: 'cesmarvin-ghcr', image: env.GOLANG_IMAGE)
                        sbomAttach(file: asset, image: env.FULL_IMAGE_TAG, credentialsId: 'cesmarvin-ghcr', orasImage: env.ORAS_IMAGE)
                        // Image, SBOM assets and OCI attachment exist: push the signed tag and make the draft release public.
                        withCredentials([usernamePassword(
                                credentialsId: 'cesmarvin',
                                usernameVariable: 'SCM_USERNAME',
                                passwordVariable: 'SCM_TOKEN'
                        )]) {
                            sh """
                                git -c credential.helper='!f() { echo username=\$SCM_USERNAME; echo password=\$SCM_TOKEN; }; f' push origin '${env.TAG_NAME}'
                            """
                        }
                        docker.image(env.GOLANG_IMAGE).inside("--entrypoint '' -u 0:0") {
                            sh '''
                                apk add --no-cache github-cli
                                gh release edit "$TAG_NAME" --repo "$GITHUB_REPOSITORY" --draft=false
                            '''
                        }
                        // Only a complete release moves 'latest'. Non-main releases got here only after confirmation in 'Resolve tag'.
                        docker.withRegistry("https://${DOCKER_REGISTRY_BASE_URL}", 'cesmarvin-ghcr') {
                            docker.image(env.FULL_IMAGE_TAG).push('latest')
                        }
                        currentBuild.description += "\nImage: ${env.DOCKER_REGISTRY_BASE_URL}/${env.DOCKER_IMAGE_NAME}:latest"
                        // Shows the new tag as latest on the next 'Build with Parameters' screen.
                        refreshParameters(env.TAG_NAME)
                    }
                }
            }
        }

        stage('Update Helm Chart') {
            when {
                expression { return params.performRelease }
            }
            steps {
                // The release is already public at this point, so a failure here must not mark it as failed.
                catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE') {
                    script {
                        withCredentials([usernamePassword(
                                credentialsId: 'cesmarvin-ghcr',
                                usernameVariable: 'GH_USERNAME',
                                passwordVariable: 'GH_TOKEN'
                        )]) {
                            def prUrl
                            docker.image(env.GOLANG_IMAGE).inside("--entrypoint '' -u 0:0") {
                                // main of gop-helm is protected, so the version bump is proposed as a pull request.
                                prUrl = sh(returnStdout: true, script: '''
                                    apk add --quiet --no-cache git github-cli
                                    cd "$(mktemp -d)"
                                    git clone -q https://github.com/cloudogu/gop-helm.git .

                                    OLD_GOP_VERSION=$(sed -n 's/^appVersion: "\\(.*\\)"$/\\1/p' Chart.yaml)
                                    OLD_GOP_VERSION_REGEX=$(echo "$OLD_GOP_VERSION" | sed 's/\\./\\\\./g')
                                    CHART_VERSION=${HELM_CHART_VERSION:-$(sed -n 's/^version: //p' Chart.yaml | awk -F. '{print $1"."$2"."$3+1}')}
                                    BRANCH="feature/update-gop-$TAG_NAME"

                                    sed -i "s/^version: .*/version: $CHART_VERSION/; s/^appVersion: .*/appVersion: \\"$TAG_NAME\\"/" Chart.yaml
                                    sed -i "s/$OLD_GOP_VERSION_REGEX/$TAG_NAME/g" README.md values.yaml tests/job_test.yaml
                                    # Links that missed earlier bumps do not contain OLD_GOP_VERSION, so they are matched by their path.
                                    sed -i -E "s#(cloudogu/gitops-playground/(refs/tags|blob)/)[0-9]+[.][0-9]+[.][0-9]+(/docs/configuration[.]schema[.]json|/docs/Configuration[.]md)#\\1$TAG_NAME\\3#g" README.md values.yaml
                                    sed -i "s/^CHART_VERSION=.*/CHART_VERSION='$CHART_VERSION'/" README.md

                                    git checkout -q -b "$BRANCH"
                                    git -c user.name="$GH_USERNAME" -c user.email="$GH_USERNAME@users.noreply.github.com" \
                                        commit -q -am "Update GOP to $TAG_NAME and chart to $CHART_VERSION"
                                    git -c credential.helper='!f() { echo username=$GH_USERNAME; echo password=$GH_TOKEN; }; f' push -q origin "$BRANCH"
                                    gh pr create --repo cloudogu/gop-helm --base main --head "$BRANCH" \
                                        --title "Update GOP to $TAG_NAME" \
                                        --body "Created by the GOP release build $BUILD_URL. Merge this PR to ship GOP $TAG_NAME with the chart, then tag main with $CHART_VERSION to publish the chart."
                                ''').trim().tokenize('\n').last()
                            }
                            currentBuild.description += "\nHelm chart PR: ${prUrl}"
                            echo "ACTION REQUIRED: Review and merge ${prUrl} to ship GOP ${env.TAG_NAME} with the Helm chart."
                            // Tells the developer who started the release that the chart PR still has to be merged.
                            emailext(
                                    subject: "ACTION REQUIRED: Merge Helm chart PR for GOP ${env.TAG_NAME}",
                                    body: "<p>Release ${env.TAG_NAME} is published. Review and merge <a href=\"${prUrl}\">${prUrl}</a> to ship it with the Helm chart.</p><p>Build: <a href=\"${env.BUILD_URL}\">${env.BUILD_URL}</a></p>",
                                    mimeType: 'text/html',
                                    recipientProviders: [[$class: 'RequesterRecipientProvider']]
                            )
                        }
                    }
                }
            }
        }

    }

    post {
        unsuccessful {
            script {
                // The release tag is created locally before packaging. Drop it so it cannot leak into the next build in this workspace.
                if (params.performRelease && env.TAG_NAME) {
                    sh 'git tag -d -- "$TAG_NAME" || true'
                }
            }
        }
        always {
            script {
                if (isTriggeredByTimer()) {
                    currentBuild.displayName = "#${env.BUILD_NUMBER} weekly"
                    emailext(
                            subject: "Weekly build ${currentBuild.currentResult}: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
                            body: '${SCRIPT, template="groovy-html.template"}',
                            mimeType: 'text/html',
                            to: env.GOP_DEVELOPERS
                    )
                }
            }
        }
        changed {
            script {
                if (!isTriggeredByTimer()) {
                    emailext(
                            subject: "${currentBuild.result}: ${env.JOB_NAME} #${env.BUILD_NUMBER}",
                            body: (env.ABORT_REASON ? "<p><b>${env.ABORT_REASON}</b></p>" : '') + '${SCRIPT, template="groovy-html.template"}',
                            mimeType: 'text/html',
                            recipientProviders: [
                                    [$class: 'DevelopersRecipientProvider'],
                                    [$class: 'RequesterRecipientProvider']
                            ]
                    )
                }
            }
        }
    }
}

boolean isTriggeredByTimer() {
    return !currentBuild.getBuildCauses('hudson.triggers.TimerTrigger$TimerTriggerCause').isEmpty()
}

boolean isTriggeredByUser() {
    return !currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause').isEmpty()
}

// Refreshes the parameter descriptions shown on the next 'Build with Parameters' screen.
void refreshParameters(String latestTag) {
    properties([parameters([
            booleanParam(defaultValue: false, name: 'forcePushImage', description: 'Pushes the image with the current git commit as tag, even when it is on a branch'),
            booleanParam(defaultValue: false, name: 'noCache', description: 'Builds the docker image without cache'),
            choice(name: 'chooseProfile', choices: PROFILES, description: 'Starts GOP with given profile only and execute tests which belongs to profile.'),
            booleanParam(defaultValue: false, name: 'performRelease', description: 'Creates a GitHub Release: tags HEAD, publishes SBOM assets to the release and pushes the image to GHCR. Outside the main branch, hover over the Resolve tag stage in the stage view and click Confirm within 5 minutes, otherwise the build is aborted.'),
            string(defaultValue: '', name: 'releaseVersion', description: "Version to release, schema x.y.z. Leave empty to use the next patch version after the latest remote tag (currently ${latestTag ?: 'none'}). Only used when performRelease is checked."),
            string(defaultValue: '', name: 'helmChartVersion', description: 'Version of the gop-helm chart that ships the release, schema x.y.z. Leave empty to increment the patch version of the chart. Only used when performRelease is checked.'),
            booleanParam(defaultValue: false, name: 'skipIntegrationTests', description: 'Skips the integration tests stage')
    ])])
}

// Creates a local annotated tag signed with the GPG key of the build user. The tag is not pushed.
void signTag(String tagName) {
    withEnv(["TAG_TO_SIGN=${tagName}"]) {
        // The key is stored with literal "\n" sequences, printf '%b' expands them
        withCredentials([string(credentialsId: 'cesmarvin_signing_gpg_privkey', variable: 'GPG_KEY')]) {
            sh '''
                export GNUPGHOME="$(mktemp -d)"
                trap 'gpgconf --kill gpg-agent; rm -rf "$GNUPGHOME"' EXIT
                printf '%b' "$GPG_KEY" | gpg --batch --import
                KEY_ID=$(gpg --list-secret-keys --with-colons | awk -F: '/^sec/ {print $5; exit}')
                # Tagger identity must match the key's UID, taken from the key itself
                UID_STR=$(gpg --list-secret-keys --with-colons "$KEY_ID" | awk -F: '/^uid/ {print $10; exit}')
                export GIT_COMMITTER_NAME="${UID_STR% <*}"
                export GIT_COMMITTER_EMAIL="${UID_STR##*<}"; GIT_COMMITTER_EMAIL="${GIT_COMMITTER_EMAIL%>}"
                git tag -d "$TAG_TO_SIGN" 2>/dev/null || true
                git -c user.signingkey="$KEY_ID" tag -s "$TAG_TO_SIGN" -m "$TAG_TO_SIGN"
            '''
        }
    }
}

// Base name of the SBOM files. With a tag the files are already named like the release assets.
String sbomName() {
    return env.TAG_NAME ? "gitops-playground-${env.TAG_NAME}.sbom" : 'sbom'
}

String nextPatchVersion(String latestTag) {
    if (!latestTag) {
        return '0.0.1'
    }
    def parts = latestTag.tokenize('.').collect { it.toInteger() }
    return "${parts[0]}.${parts[1]}.${parts[2] + 1}"
}