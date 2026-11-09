// Optional administrator-owned CI integration. Standard Jenkins needs no shared library.
if (env.INSTABOX_PLUGIN_CI_LIBRARY?.trim()) {
    library(env.INSTABOX_PLUGIN_CI_LIBRARY)
    checkJenkinsPlugin()
} else {
    properties([disableConcurrentBuilds(), buildDiscarder(logRotator(numToKeepStr: '2')),
        parameters([string(name: 'SOURCE_SHA', defaultValue: '',
            description: 'Exact main commit to build. Empty inputs fail.')])])
    def revision = params.SOURCE_SHA
    if (!(revision instanceof String) || !(revision ==~ /[0-9a-f]{40}/)) {
        error('SOURCE_SHA must identify the exact main commit')
    }
    timeout(time: 40, unit: 'MINUTES') {
        node('instabox-plugin-build') {
            deleteDir()
            def failed = true
            try {
                stage('Checkout') {
                    checkout scm
                    withEnv(["EXPECTED_SOURCE_SHA=${revision}"]) {
                        sh 'test "$(git rev-parse HEAD)" = "$EXPECTED_SOURCE_SHA"'
                    }
                }
                stage('Verify and package') {
                    sh 'bash ci/check.sh'
                }
                failed = false
            } finally {
                try {
                    archiveArtifacts(artifacts: 'target/*.hpi,target/surefire-reports/*.xml',
                        allowEmptyArchive: failed, fingerprint: true, followSymlinks: false)
                } finally {
                    def temporary = pwd(tmp: true)
                    deleteDir()
                    dir(temporary) { deleteDir() }
                }
            }
        }
    }
}
