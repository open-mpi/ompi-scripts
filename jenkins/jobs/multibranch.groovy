// Job DSL: multibranch pipeline jobs for Open MPI.
//
// DRAFT, not yet validated in staging.
//
// Every value here comes from the job's config.xml on the old controller.
// Several of them protect build history and must not change (runbook 1.5,
// 1.6):
//   - the branch source "id" (a new id makes Jenkins treat every branch and
//     PR as new, deleting their history and rebuilding them all)
//   - the orphaned item strategy (a tighter value prunes branch jobs)
//
// To keep these exact, the source and orphaned item strategy are written as
// XML through configure blocks, matching config.xml element for element.
//
// Preprod and production jobs use the same helpers. To promote a preprod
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

// Set (or create) a child element's text value.
def setChild(node, String name, Object value) {
    (node / name).setValue(value.toString())
}

def multibranchCommon(Map cfg) {
    // The trait and branch-property closures are defined at script level.
    // Resolve their element names against the XML builder, not the script.
    [cfg.traits, cfg.branchProperties].each { it.resolveStrategy = Closure.DELEGATE_FIRST }
    multibranchPipelineJob(cfg.name) {
        displayName(cfg.displayName)
        description(cfg.description)
        factory {
            workflowBranchProjectFactory {
                scriptPath(cfg.scriptPath)
            }
        }
        configure { project ->
            setChild(project, 'disabled', cfg.disabled || ALL_JOBS_DISABLED)

            def ois = project / 'orphanedItemStrategy'
            ois.attributes().put('class', 'com.cloudbees.hudson.plugins.folder.computed.DefaultOrphanedItemStrategy')
            setChild(ois, 'pruneDeadBranches', true)
            setChild(ois, 'daysToKeep', cfg.orphanDaysToKeep)
            setChild(ois, 'numToKeep', cfg.orphanNumToKeep)
            setChild(ois, 'abortBuilds', cfg.orphanAbortBuilds)

            def triggers = project / 'triggers'
            triggers.children().clear()
            triggers << 'com.cloudbees.hudson.plugins.folder.computed.PeriodicFolderTrigger' {
                spec(cfg.scanSpec)
                interval(cfg.scanIntervalMs)
            }

            (project / 'sources' / 'data') << 'jenkins.branch.BranchSource' {
                source(class: 'org.jenkinsci.plugins.github_branch_source.GitHubSCMSource') {
                    id(cfg.sourceId)
                    apiUri('https://api.github.com')
                    credentialsId('685fec23-8b63-482f-9460-cea10efa585a')
                    repoOwner(cfg.repoOwner)
                    repository(cfg.repository)
                    repositoryUrl(cfg.repositoryUrl)
                    traits(cfg.traits)
                }
                strategy(class: 'jenkins.branch.DefaultBranchPropertyStrategy', cfg.branchProperties)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// PR and branch CI builds
// ---------------------------------------------------------------------------

def prTraitsProduction = {
    'org.jenkinsci.plugins.github__branch__source.BranchDiscoveryTrait' {
        strategyId(1)
    }
    'org.jenkinsci.plugins.github__branch__source.OriginPullRequestDiscoveryTrait' {
        strategyId(2)
    }
    'org.jenkinsci.plugins.github__branch__source.ForkPullRequestDiscoveryTrait' {
        strategyId(2)
        trust(class: 'org.jenkinsci.plugins.github_branch_source.ForkPullRequestDiscoveryTrait$TrustContributors')
    }
    'jenkins.scm.impl.trait.WildcardSCMHeadFilterTrait' {
        includes('*')
        excludes('backport/* copilot/* topic/*')
    }
    'org.jenkinsci.plugins.github__branch__source.IgnoreDraftPullRequestFilterTrait'()
    'jenkins.plugins.git.traits.CloneOptionTrait' {
        extension(class: 'hudson.plugins.git.extensions.impl.CloneOption') {
            shallow(false)
            noTags(false)
            reference('')
            timeout(3)
            honorRefspec(false)
        }
    }
    'jenkins.plugins.git.traits.SubmoduleOptionTrait' {
        extension(class: 'hudson.plugins.git.extensions.impl.SubmoduleOption') {
            disableSubmodules(false)
            recursiveSubmodules(true)
            trackingSubmodules(false)
            reference('')
            parentCredentials(false)
            timeout(3)
            shallow(false)
        }
    }
    'jenkins.plugins.git.traits.WipeWorkspaceTrait' {
        extension(class: 'hudson.plugins.git.extensions.impl.WipeWorkspace')
    }
}

def prBranchPropertiesProduction = {
    properties(class: 'java.util.Arrays$ArrayList') {
        a(class: 'jenkins.branch.BranchProperty-array') {
            'com.adobe.jenkins.github__pr__comment__build.TriggerPRCommentBranchProperty' {
                allowUntrusted(false)
                minimumPermissions('WRITE')
                rescanOnMissingJob(false)
                commentBody('.*bot:(aws:|ompi:)?((retest)|(recheck)).*')
                addReaction(false)
            }
        }
    }
}

multibranchCommon(
    name: 'open-mpi.pull_request-v2',
    displayName: 'CI Build Tests',
    description: 'CI build test (both commit and pull request) for the Open MPI project.',
    scriptPath: '.ci/community-jenkins/Jenkinsfile',
    disabled: false,
    orphanDaysToKeep: 2,
    orphanNumToKeep: 10,
    orphanAbortBuilds: true,
    scanSpec: 'H/30 * * * *',
    scanIntervalMs: '28800000',
    sourceId: '1a296a2d-695d-40bd-bdcd-41b09295e5e1',
    repoOwner: 'open-mpi',
    repository: 'ompi',
    repositoryUrl: 'https://github.com/open-mpi/ompi',
    traits: prTraitsProduction,
    branchProperties: prBranchPropertiesProduction,
)

def prTraitsPreprod = {
    'org.jenkinsci.plugins.github__branch__source.BranchDiscoveryTrait' {
        strategyId(1)
    }
    'org.jenkinsci.plugins.github__branch__source.OriginPullRequestDiscoveryTrait' {
        strategyId(1)
    }
    'org.jenkinsci.plugins.github__branch__source.ForkPullRequestDiscoveryTrait' {
        strategyId(1)
        trust(class: 'org.jenkinsci.plugins.github_branch_source.ForkPullRequestDiscoveryTrait$TrustPermission')
    }
    'jenkins.plugins.git.traits.SubmoduleOptionTrait' {
        extension(class: 'hudson.plugins.git.extensions.impl.SubmoduleOption') {
            disableSubmodules(false)
            recursiveSubmodules(true)
            trackingSubmodules(false)
            reference('')
            parentCredentials(false)
            shallow(false)
        }
    }
    'jenkins.plugins.git.traits.CleanBeforeCheckoutTrait' {
        extension(class: 'hudson.plugins.git.extensions.impl.CleanBeforeCheckout') {
            deleteUntrackedNestedRepositories(true)
        }
    }
}

multibranchCommon(
    name: 'preprod.open-mpi.pull_request',
    displayName: 'Open MPI Pull Requests (PreProd)',
    description: 'Open MPI main development repository',
    scriptPath: '.ci/community-jenkins/Jenkinsfile',
    disabled: true,
    orphanDaysToKeep: -1,
    orphanNumToKeep: -1,
    orphanAbortBuilds: true,
    scanSpec: 'H/30 * * * *',
    scanIntervalMs: '28800000',
    sourceId: '1a296a2d-695d-40bd-bdcd-41b09295e5e1',
    repoOwner: 'bwbarrett',
    repository: 'ompi',
    repositoryUrl: 'https://github.com/bwbarrett/ompi',
    traits: prTraitsPreprod,
    branchProperties: { properties(class: 'empty-list') },
)

// ---------------------------------------------------------------------------
// Nightly tarballs
// ---------------------------------------------------------------------------

def nightlyTraits = {
    'org.jenkinsci.plugins.github__branch__source.BranchDiscoveryTrait' {
        strategyId(1)
    }
    'jenkins.scm.impl.trait.RegexSCMHeadFilterTrait' {
        regex('main|v[0-9]+\\.[0-9]+\\.x')
    }
    'org.jenkinsci.plugins.github.notifications.GithubSkipNotifications'()
}

// The nightly Jenkinsfile sets its own cron trigger; branch events must not
// start builds.
def nightlyBranchProperties = {
    properties(class: 'java.util.Arrays$ArrayList') {
        a(class: 'jenkins.branch.BranchProperty-array') {
            'jenkins.branch.NoTriggerBranchProperty' {
                triggeredBranchesRegex('^$')
                strategy('NONE')
            }
        }
    }
}

multibranchCommon(
    name: 'open-mpi.nightly-tarball',
    displayName: 'Nightly Tarball Builder',
    description: 'Job to build the nightly tarballs for Open MPI',
    scriptPath: '.ci/community-jenkins/Jenkinsfile-nightly-tarball',
    disabled: false,
    orphanDaysToKeep: 14,
    orphanNumToKeep: 28,
    orphanAbortBuilds: false,
    scanSpec: 'H H/4 * * *',
    scanIntervalMs: '86400000',
    sourceId: '1',
    repoOwner: 'open-mpi',
    repository: 'ompi',
    repositoryUrl: 'https://github.com/open-mpi/ompi.git',
    traits: nightlyTraits,
    branchProperties: nightlyBranchProperties,
)

multibranchCommon(
    name: 'preprod.open-mpi.nightly-tarball',
    displayName: 'Preprod Nightly Tarball Builder',
    description: 'Open MPI main development repository',
    scriptPath: '.ci/community-jenkins/Jenkinsfile-nightly-tarball',
    disabled: true,
    orphanDaysToKeep: 14,
    orphanNumToKeep: 28,
    orphanAbortBuilds: false,
    scanSpec: 'H H/4 * * *',
    scanIntervalMs: '86400000',
    sourceId: '1',
    repoOwner: 'bwbarrett',
    repository: 'ompi',
    repositoryUrl: 'https://github.com/bwbarrett/ompi.git',
    traits: nightlyTraits,
    branchProperties: nightlyBranchProperties,
)
