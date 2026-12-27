// Separate, access-controlled Pipeline from protected main. It never runs a build from a pull request.
properties([disableConcurrentBuilds(), parameters([
    string(name: 'SOURCE_SHA', defaultValue: '', description: 'Verified main commit.'),
    string(name: 'VERIFY_BUILD', defaultValue: '', description: 'Accepted verify job build number.'),
    booleanParam(name: 'PUBLISH', defaultValue: false, description: 'Publish the verified pair as a prerelease.')
])])

def revision = params.SOURCE_SHA
def accepted = params.VERIFY_BUILD
def verifyJob = env.INSTABOX_VERIFY_JOB
if (!(revision ==~ /[0-9a-f]{40}/) || !(accepted ==~ /[1-9][0-9]*/) || !verifyJob?.trim()) {
    error('Specify an approved verify job, build number and source commit')
}
if (params.PUBLISH != null && !(params.PUBLISH instanceof Boolean)) {
    error('PUBLISH must be a checkbox')
}
if (params.PUBLISH == true && !currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause')) {
    error('Prerelease publication requires an authorized manual build')
}

timeout(time: 10, unit: 'MINUTES') {
    node('instabox-plugin-release') {
        deleteDir()
        def origin
        try {
            stage('Check accepted package') {
                def checked = checkout(scm)
                if (checked.GIT_COMMIT != revision) {
                    error('The protected checkout does not match SOURCE_SHA')
                }
                origin = checked.GIT_URL
                // Only a successful build for this SHA can be selected. Its number must also match.
                dir('accepted') {
                    deleteDir()
                    copyArtifacts projectName: verifyJob, selector: [$class: 'StatusBuildSelector', stable: true],
                        parameters: "SOURCE_SHA=${revision}", includeBuildNumberInTargetPath: true,
                        filter: 'target/instabox.hpi,target/instabox.hpi.sha256'
                }
                withEnv(["SOURCE_SHA=${revision}", "VERIFY_BUILD=${accepted}"]) {
                    sh 'python3 -B ci/hpi.py "accepted/$VERIFY_BUILD/target" "$SOURCE_SHA"'
                }
            }
            if (params.PUBLISH == true) {
                stage('Publish prerelease') {
                    withEnv(["SOURCE_SHA=${revision}", "VERIFY_BUILD=${accepted}", "GIT_URL=${origin}", 'PUBLISH=true']) {
                        withCredentials([string(credentialsId: env.INSTABOX_RELEASE_CREDENTIALS_ID, variable: 'GH_TOKEN')]) {
                            sh 'python3 -B ci/prerelease.py'
                        }
                    }
                }
            }
        } finally {
            def temporary = pwd(tmp: true)
            deleteDir()
            dir(temporary) { deleteDir() }
        }
    }
}
