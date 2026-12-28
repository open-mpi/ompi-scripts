// Job DSL: single-branch pipeline jobs, the maintenance folder, and the
// AMI Builder freestyle job.
//
// DRAFT, not yet validated in staging.
//
// Values come from each job's config.xml on the old controller. Job names,
// including the "nightly-builds/" folder prefix, must not change: a renamed
// job is a new job with empty history (runbook 1.5).
//
// Preprod and production jobs use the same helper. To promote a preprod
// change, copy the preprod map's values into the production map.

import groovy.transform.Field

// Staging kill switch: CASC_JOBS_DISABLED="true" in /etc/jenkins/casc.env
// creates every job disabled, so a staging controller never runs
// production's builds, scans, or timers. Production sets "false".
@Field final boolean ALL_JOBS_DISABLED = parseJobsDisabled(System.getenv('CASC_JOBS_DISABLED'))

boolean parseJobsDisabled(String value) {
    if (value == 'true') return true
    if (value == 'false') return false
    throw new IllegalArgumentException("CASC_JOBS_DISABLED must be \"true\" or \"false\", got: ${value}")
}

@Field final String GITHUB_CREDENTIAL = '685fec23-8b63-482f-9460-cea10efa585a'

// The folder must exist before the jobs inside it.
folder('nightly-builds') {
    displayName('Maintenance Jobs')
}

// Build an XML node from a builder closure defined at script level.
// Do not pass such a closure to "<<" inside a configure block: Job DSL's
// leftShift(Closure) logs the closure in a GString, which calls it with the
// script as owner, and element names then fail as missing script methods.
// Build the Node here instead and append the Node.
Node xmlNode(Closure body) {
    body.resolveStrategy = Closure.DELEGATE_FIRST
    Node wrapper = (Node) new NodeBuilder().invokeMethod('wrapper', body)
    assert wrapper.children().size() == 1 : 'xmlNode body must define exactly one element'
    (Node) wrapper.children()[0]
}

def scriptsPipeline(Map cfg) {
    if (cfg.parameters) {
        cfg.parameters.resolveStrategy = Closure.DELEGATE_FIRST
    }
    pipelineJob(cfg.name) {
        displayName(cfg.displayName)
        description(cfg.description)
        if (cfg.disabled || ALL_JOBS_DISABLED) {
            disabled()
        }
        logRotator {
            daysToKeep(cfg.discardDays)
            numToKeep(cfg.discardNum)
            artifactDaysToKeep(cfg.get('artifactDays', -1))
            artifactNumToKeep(cfg.get('artifactNum', -1))
        }
        if (cfg.githubProjectUrl) {
            properties {
                githubProjectUrl(cfg.githubProjectUrl)
            }
        }
        if (cfg.parameters) {
            parameters(cfg.parameters)
        }
        definition {
            cpsScm {
                scm {
                    git {
                        remote {
                            url(cfg.scriptsRepo)
                            credentials(GITHUB_CREDENTIAL)
                        }
                        branch(cfg.scriptsBranch)
                        if (cfg.checkoutDir) {
                            extensions {
                                relativeTargetDirectory(cfg.checkoutDir)
                            }
                        }
                    }
                }
                scriptPath(cfg.scriptPath)
                lightweight(true)
            }
        }
        configure { project ->
            def props = project / 'properties'
            if (cfg.containsKey('disableConcurrentAbortPrevious')) {
                props << 'org.jenkinsci.plugins.workflow.job.properties.DisableConcurrentBuildsJobProperty' {
                    abortPrevious(cfg.disableConcurrentAbortPrevious)
                }
            }
            def triggers = props / 'org.jenkinsci.plugins.workflow.job.properties.PipelineTriggersJobProperty' / 'triggers'
            if (cfg.triggers) {
                triggers << cfg.triggers
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Release tarball builder
// ---------------------------------------------------------------------------

def tarballParameters = {
    stringParam('REF', '',
        'Git reference to build.  This can be a branch name (origin/master), a tag (v3.0.0), or a sha1 ref.')
    choiceParam('Build_type', ['Scratch', 'Release', 'Pre-Release'],
        'Target build style.  Release will build a tarball without any greek version (ie, no rc1).  ' +
        'Pre-release will build a tarball with a greek version.  Both "Release" and "Pre-Release" ' +
        'require the Git reference to be a tag and will publish the build artifacts into the release ' +
        'S3 bucket.  Scratch builds build with the full version number in VERSION, REF can be a tag, ' +
        'a hash, or a branch name, and the output is pushed to a unique URL in the open-mpi-scratch S3 bucket.')
}

scriptsPipeline(
    name: 'open-mpi.dist.create-tarball',
    displayName: 'Release Tarball Builder',
    description: 'Build tarball of Open MPI and stage for release.',
    disabled: false,
    discardDays: 180,
    discardNum: 100,
    githubProjectUrl: 'https://github.com/open-mpi/ompi/',
    parameters: tarballParameters,
    scriptsRepo: 'https://github.com/open-mpi/ompi-scripts.git',
    scriptsBranch: '*/master',
    checkoutDir: 'ompi-scripts',
    scriptPath: 'jenkins/open-mpi.dist.create-tarball.groovy',
    disableConcurrentAbortPrevious: false,
)

scriptsPipeline(
    name: 'preprod.open-mpi.dist.create-tarball',
    displayName: 'Open MPI Tarball Builder (PreProd)',
    description: 'Build tarball of Open MPI and stage for release.\r\n' +
        'This preprod test builds against the primary Open MPI tree (https://github.com/open-mpi/ompi)\r\n' +
        'Note that the Pipeline source may need to be modified depending on the source of development changes.',
    disabled: true,
    discardDays: 14,
    discardNum: 5,
    artifactDays: 14,
    artifactNum: 5,
    githubProjectUrl: 'https://github.com/open-mpi/ompi/',
    parameters: tarballParameters,
    scriptsRepo: 'https://github.com/bwbarrett/ompi-scripts.git',
    scriptsBranch: '*/jenkins/release-builder-check-bare-build',
    checkoutDir: 'ompi-scripts',
    scriptPath: 'jenkins/open-mpi.dist.create-tarball.groovy',
    disableConcurrentAbortPrevious: false,
)

// ---------------------------------------------------------------------------
// Coverity
// ---------------------------------------------------------------------------

// Starts a Coverity run when the main branch's latest nightly snapshot
// changes. Written as XML because the URLTrigger plugin's Job DSL support
// is uncertain; matches config.xml exactly.
def coverityUrlTrigger = xmlNode {
    'org.jenkinsci.plugins.urltrigger.URLTrigger' {
        spec('H/15 * * * *')
        entries {
            'org.jenkinsci.plugins.urltrigger.URLTriggerEntry' {
                url('https://download.open-mpi.org/nightly/open-mpi/main/latest_snapshot.txt')
                followRedirects(false)
                proxyActivated(false)
                checkStatus(false)
                statusCode(200)
                timeout(300)
                checkETag(false)
                checkLastModificationDate(false)
                inspectingContent(true)
                useGlobalEnvVars(false)
                contentTypes {
                    'org.jenkinsci.plugins.urltrigger.content.SimpleContentType'()
                }
                requestHeaders()
            }
        }
        labelRestriction(false)
    }
}

scriptsPipeline(
    name: 'open-mpi.dist.coverity-builder',
    displayName: 'Nightly Coverity Submission',
    description: 'Run Coverity on most recent tarball from Open MPI main branch.',
    disabled: false,
    discardDays: 14,
    discardNum: -1,
    scriptsRepo: 'https://github.com/open-mpi/ompi-scripts.git',
    scriptsBranch: '*/master',
    checkoutDir: 'ompi-scripts',
    scriptPath: 'jenkins/open-mpi.coverity.execute.groovy',
    disableConcurrentAbortPrevious: true,
    triggers: coverityUrlTrigger,
)

scriptsPipeline(
    name: 'preprod.open-mpi.dist.coverity-builder',
    displayName: 'Open MPI Coverity Builder (PreProd)',
    description: 'Run Coverity on most recent tarball from Open MPI main branch.',
    disabled: true,
    discardDays: 14,
    discardNum: -1,
    scriptsRepo: 'https://github.com/bwbarrett/ompi-scripts.git',
    scriptsBranch: '*/jenkins/coverity-upload-name',
    checkoutDir: 'ompi-scripts',
    scriptPath: 'jenkins/open-mpi.coverity.execute.groovy',
    disableConcurrentAbortPrevious: true,
)

// ---------------------------------------------------------------------------
// Maintenance jobs (folder "nightly-builds", defined at the top)
// ---------------------------------------------------------------------------

scriptsPipeline(
    name: 'nightly-builds/open-mpi.coverity.tool_downloader',
    displayName: 'Coverity Tool Download',
    description: 'Every Sunday download the latest Coverity toolkit tarball and move it to S3 for use by the nightly tarballs.',
    disabled: false,
    discardDays: 14,
    discardNum: -1,
    scriptsRepo: 'https://github.com/open-mpi/ompi-scripts.git',
    scriptsBranch: '*/master',
    scriptPath: 'jenkins/open-mpi.coverity.tool_downloader.groovy',
    triggers: xmlNode {
        'hudson.triggers.TimerTrigger' {
            spec('H H * * 0')
        }
    },
)

// Builds the agent AMIs with Packer. Runs on the controller ("headnode"),
// using the controller's instance role. The old "Always run" conditional
// wrapper is dropped (it had no effect); the shell step keeps its
// 180-minute absolute timeout.
job('nightly-builds/AMI Builder') {
    description('Build new AMIs for CI tests')
    if (ALL_JOBS_DISABLED) {
        disabled()
    }
    logRotator {
        numToKeep(8)
    }
    properties {
        githubProjectUrl('https://github.com/open-mpi/ompi-scripts/')
    }
    label('headnode')
    concurrentBuild(false)
    scm {
        git {
            remote {
                url('https://github.com/open-mpi/ompi-scripts.git')
                credentials(GITHUB_CREDENTIAL)
            }
            branch('*/master')
        }
    }
    triggers {
        cron('H H(0-4) * * 0')
    }
    configure { project ->
        project / 'builders' << 'hudson.plugins.build__timeout.BuildStepWithTimeout' {
            strategy(class: 'hudson.plugins.build_timeout.impl.AbsoluteTimeOutStrategy') {
                timeoutMinutes(180)
            }
            buildStep(class: 'hudson.tasks.Shell') {
                command('''cd jenkins
# Make sure all the right packer modules are loaded.  This is cheap and safe to call
# multiple times, so just call it every time.
packer init jenkins-amis.pkr.hcl
# for diagnostics, print the list of AMIs we're going to try and build.
./build-amis.sh -l
# Build the AMIs
./build-amis.sh -p''')
                configuredLocalRules()
            }
            operationList(class: 'empty-list')
        }
    }
}
