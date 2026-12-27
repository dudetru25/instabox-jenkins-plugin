properties([disableConcurrentBuilds(), buildDiscarder(logRotator(numToKeepStr: '2')),
    parameters([string(name: 'SOURCE_SHA', defaultValue: '',
        description: 'Full commit approved for this checkout.')])])

def revision = params.SOURCE_SHA
if (!(revision instanceof String) || !(revision ==~ /[0-9a-f]{40}/)) {
    error('SOURCE_SHA must identify the exact approved commit')
}

timeout(time: 60, unit: 'MINUTES') {
    node('instabox-plugin-build') {
        deleteDir()
        try {
            stage('Checkout') {
                if (checkout(scm).GIT_COMMIT != revision) {
                    error('The SCM checkout does not match SOURCE_SHA')
                }
            }
            stage('Verify and package') {
                try {
                    withEnv(["SOURCE_SHA=${revision}"]) {
                        sh 'bash ci/check.sh'
                    }
                } finally {
                    archiveArtifacts artifacts: 'target/surefire-reports/TEST-*.xml',
                        allowEmptyArchive: true, followSymlinks: false
                }
            }
            stage('Archive') {
                // Both files must exist. A glob alone succeeds when just one file matches.
                withEnv(["SOURCE_SHA=${revision}"]) {
                    sh 'python3 -B ci/hpi.py target "$SOURCE_SHA"'
                }
                archiveArtifacts artifacts: 'target/instabox.hpi,target/instabox.hpi.sha256',
                    fingerprint: true, followSymlinks: false
            }
        } finally {
            def temporary = pwd(tmp: true)
            deleteDir()
            dir(temporary) { deleteDir() }
        }
    }
}
