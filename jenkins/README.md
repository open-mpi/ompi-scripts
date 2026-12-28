# Open MPI community Jenkins: configuration

The Open MPI community Jenkins controller
(<https://jenkins.open-mpi.org/jenkins/>) is configured entirely from this
directory. System settings, credentials, the EC2 cloud and every job are
defined here and applied with [Jenkins Configuration as Code
(JCasC)](https://plugins.jenkins.io/configuration-as-code/) and
[Job DSL](https://plugins.jenkins.io/job-dsl/).

**Changes made in the Jenkins web UI are overwritten** the next time the
configuration is applied. To change Jenkins, change the files here, get
the change reviewed and merged, and deploy it.

This repository is public. Never commit a secret, password, token, private
key, or AWS account-specific ID. See [What must never be
committed](#what-must-never-be-committed).

## Contents

- [Layout](#layout)
- [How the controller is set up](#how-the-controller-is-set-up)
- [Deploying a change](#deploying-a-change)
- [Adding a job](#adding-a-job)
- [Changing or removing a job](#changing-or-removing-a-job)
- [Common changes](#common-changes)
- [What must never be committed](#what-must-never-be-committed)
- [Troubleshooting and rollback](#troubleshooting-and-rollback)

## Layout

| Path | What it holds |
|---|---|
| `casc/jenkins.yaml` | Core settings: security realm (GitHub OAuth), permission matrix, built-in node, views, script approvals, admin monitors |
| `casc/credentials.yaml` | Jenkins credentials. Values come from AWS Secrets Manager |
| `casc/clouds.yaml` | The EC2 cloud and its agent templates (one per OS and architecture) |
| `casc/unclassified.yaml` | Global plugin settings: URL, GitHub, Slack, email, default build discarder, tools |
| `casc/jobs.yaml` | Tells JCasC which Job DSL scripts to run |
| `jobs/pipelines.groovy` | Single-branch pipeline jobs, the `nightly-builds` folder, and the `AMI Builder` freestyle job |
| `jobs/multibranch.groovy` | Multibranch jobs (PR builds, nightly tarballs) |
| `plugins.txt` | Pinned plugin versions |
| `deploy/apply-config.sh` | Deploys a merged commit to a controller |
| `deploy/casc.env.example` | Names of the per-controller settings (no values) |
| `*.groovy`, `*.sh`, `*.py` in this directory | The pipeline scripts and helper scripts the jobs run. These are not configuration and are read by builds directly from `master` |

Pipelines for the Open MPI source tree itself live in the `ompi`
repository under `.ci/community-jenkins/`.

## How the controller is set up

You only need this section to understand the moving parts. Nothing here
changes in a normal deploy.

- **Host.** An EC2 instance running Ubuntu, Jenkins from the official
  Jenkins LTS apt repository (version held with `apt-mark hold`), and
  OpenJDK 25. Apache on the same host terminates TLS and proxies
  `/jenkins/` to Jenkins on `127.0.0.1:8081`.
- **Service.** systemd unit `jenkins`, with a drop-in at
  `/etc/systemd/system/jenkins.service.d/override.conf` that sets
  `CASC_JENKINS_CONFIG=/var/lib/jenkins/casc` and loads
  `EnvironmentFile=/etc/jenkins/casc.env`.
- **Per-controller settings.** `/etc/jenkins/casc.env` holds values that
  differ between controllers or must not be public, as `CASC_*`
  variables: URL, OAuth client ID, EC2 cloud name, region, zone, subnet,
  security group, AMI owner account, instance profile ARNs, and
  `CASC_JOBS_DISABLED`. The files in `casc/` refer to them as
  `${CASC_...}`. `deploy/casc.env.example` lists every name.
- **Secrets.** Stored in AWS Secrets Manager under the `jenkins/` prefix,
  for example `jenkins/slack-token`, and referenced in the YAML as
  `${jenkins/slack-token}`. The controller reads them with its EC2
  instance profile, which can read only `jenkins/*`.
- **What gets deployed.** `apply-config.sh` copies `casc/` to
  `/var/lib/jenkins/casc/` and `jobs/` to `/var/lib/jenkins/casc-jobs/`,
  installs the plugins in `plugins.txt`, and restarts Jenkins. On
  startup, JCasC applies the YAML and runs the Job DSL scripts. The
  applied commit is recorded in `/var/lib/jenkins/casc-applied-commit`.
- **Who can do what.** Admin access comes only from membership of the
  GitHub team `open-mpi/ompi-jenkins-admin`. Members of the `open-mpi`
  GitHub org can build and cancel jobs. Everyone else, including any
  logged-in GitHub user, can only read.

## Deploying a change

Every change follows the same path: edit, review, merge to `master`,
deploy. You need to be in the `ompi-jenkins-admin` team to review and
deploy, and to have SSH access with `sudo` on the controller.

### 1. Make the change

Edit the files in `casc/`, `jobs/`, or `plugins.txt` on a branch.
Then check the YAML parses:

```bash
python3 -c 'import sys, yaml; [yaml.safe_load(open(f)) for f in sys.argv[1:]]' jenkins/casc/*.yaml
```

Job DSL scripts can only be checked by running them in Jenkins.

### 2. Get it reviewed and merged

Open a pull request against `master` in `open-mpi/ompi-scripts`. Treat
changes under `jenkins/casc/`, `jenkins/jobs/` and `jenkins/plugins.txt`
as admin changes: they can change who can log in, what builds can do, and
what runs on the controller. Another admin should review them.

Commits need a `Signed-off-by:` line (`git commit -s`), like the rest of
the repository.

### 3. Deploy

`apply-config.sh` refuses any commit that is not on `master`, shows the
diff against the commit currently deployed, and asks before changing
anything. Deploying restarts Jenkins.

1. **Let running builds finish.** In the UI: Manage Jenkins → Prepare for
   Shutdown. Wait until no builds are running. The restart aborts any
   build that is still running.
2. **On the controller**, update the script's own copy of the repository
   and run the deploy script from the commit you are deploying:
   ```bash
   COMMIT=$(git ls-remote https://github.com/open-mpi/ompi-scripts.git refs/heads/master | cut -f1)
   sudo -u jenkins git -C /var/lib/jenkins/casc-src fetch --quiet origin master
   sudo -u jenkins git -C /var/lib/jenkins/casc-src checkout --quiet --detach "$COMMIT"
   sudo /var/lib/jenkins/casc-src/jenkins/deploy/apply-config.sh "$COMMIT"
   ```
   Read the diff it prints. It should contain only your change. Answer
   `y` to continue.
3. **Watch the startup log** until Jenkins is up:
   ```bash
   sudo journalctl -u jenkins -f
   ```
   Wait for `Jenkins is fully up and running`. A
   `ConfiguratorException` or `Failed ConfigurationAsCode.init` means the
   configuration did not apply; see
   [Troubleshooting and rollback](#troubleshooting-and-rollback).
4. **Check the result** in the UI. Manage Jenkins → Configuration as Code
   → View Configuration shows what was applied. Open any job you changed
   and check its configuration. Quiet mode is cleared by the restart.

## Adding a job

Jobs are defined in Groovy with Job DSL. The build logic itself (the
`Jenkinsfile` or pipeline script) lives in a repository; the Job DSL only
says where to find it, when to run it, and how long to keep history.

### Choose the kind of job

| You want | Use | Defined in |
|---|---|---|
| A pipeline from a script in this repo, run manually or on a timer | `scriptsPipeline(...)` | `jobs/pipelines.groovy` |
| A pipeline per branch and/or PR of a GitHub repo | `multibranchCommon(...)` | `jobs/multibranch.groovy` |
| Something else | Plain Job DSL (`pipelineJob`, `job`, `folder`, ...) | Either file, or a new file (see below) |

The [Job DSL API viewer](https://jenkins.open-mpi.org/jenkins/plugin/job-dsl/api-viewer/index.html)
on the controller lists every method available with the installed
plugins.

### Example: a new pipeline from this repository

1. Write the pipeline script, for example
   `jenkins/open-mpi.example.groovy`, and use explicit agent labels
   (`node('linux') { ... }`). Labels come from the agent templates in
   `casc/clouds.yaml`. Do not use the `headnode` label for new jobs: it
   runs on the controller itself.
2. Add the job to `jobs/pipelines.groovy`:
   ```groovy
   scriptsPipeline(
       name: 'open-mpi.example',
       displayName: 'Example job',
       description: 'What this job does and who owns it.',
       disabled: false,
       discardDays: 30,            // keep builds for 30 days ...
       discardNum: 50,             // ... and at most 50 builds (-1 = no limit)
       scriptsRepo: 'https://github.com/open-mpi/ompi-scripts.git',
       scriptsBranch: '*/master',
       checkoutDir: 'ompi-scripts', // optional: check the repo out into this subdirectory
       scriptPath: 'jenkins/open-mpi.example.groovy',
       disableConcurrentAbortPrevious: false, // optional: no concurrent builds
       triggers: xmlNode {          // optional
           'hudson.triggers.TimerTrigger' {
               spec('H 3 * * *')    // daily, around 03:00 UTC
           }
       },
   )
   ```
   Other options the helper takes: `parameters` (a Job DSL `parameters`
   closure, see `tarballParameters`), `githubProjectUrl`, `artifactDays`,
   and `artifactNum`. Read `scriptsPipeline` at the top of the file for
   the full list.
3. Open a pull request, merge, and deploy. The job
   appears after the restart.

To put a job in a folder, use the full name, for example
`'nightly-builds/open-mpi.example'`. The folder must be defined first in
the same file.

### Example: a new multibranch job

Copy one of the `multibranchCommon(...)` calls in `jobs/multibranch.groovy`
and change `name`, `displayName`, `description`, `scriptPath`, the
repository fields, and the traits. Give the branch source a new unique
`sourceId`, for example the output of `uuidgen`, and **never change it
afterwards** (see below). Start with `disabled: true` in production if you
want to check the first branch scan before builds start.

### Adding a new Job DSL file

To keep a group of jobs in its own file, create `jobs/<name>.groovy` and
add it to `casc/jobs.yaml`:

```yaml
jobs:
- file: /var/lib/jenkins/casc-jobs/pipelines.groovy
- file: /var/lib/jenkins/casc-jobs/multibranch.groovy
- file: /var/lib/jenkins/casc-jobs/<name>.groovy
```

Each file is a separate script. Copy the `ALL_JOBS_DISABLED` lines from
the top of an existing file, and use them in your jobs.

### Rules that protect build history

- **Never rename a job or move it to another folder.** Jenkins treats the
  new name as a new job with no history. The old job stays, unmanaged.
- **Never change a multibranch job's `sourceId`.** Jenkins treats every
  branch and PR as new, deletes the existing branch jobs and their
  history, and rebuilds all of them at once on EC2.
- **Be careful when lowering `discardDays`/`discardNum` or the
  multibranch `orphanDaysToKeep`/`orphanNumToKeep`.** Old builds and
  closed-PR jobs beyond the new limit are deleted on the next build or
  scan.

### A Job DSL pitfall

Inside a `configure { ... }` block, write XML elements inline
(`node << 'element.Name' { ... }`). Do not append a closure that was
defined at the top of the script (`node << someClosure`): Job DSL calls
it without an XML builder, and startup fails with `No signature of
method: script.<element name>()`. Use the `xmlNode { ... }` helper in
`jobs/pipelines.groovy` to build such fragments.

## Changing or removing a job

- **Changing a job:** edit its definition and deploy. Do not change it in
  the UI; the next deploy overwrites UI changes.
- **Removing a job:** delete its definition, merge and deploy, then delete
  the job in the UI. Job DSL run from JCasC never deletes jobs, so this
  step is always manual and deletes the job's history. Make sure that is
  what you want.

## Common changes

### Permissions

Edit `jenkins.authorizationStrategy.globalMatrix.entries` in
`casc/jenkins.yaml`. Entries are GitHub org names (`open-mpi`), teams
(`open-mpi*ompi-jenkins-admin`), or users. Keep `authenticated` at
read-only: with GitHub OAuth, any GitHub account can log in. Before
deploying a change to the admin entry, make sure at least one person can
still log in as admin, or you will lock everyone out.

### A new or changed credential

1. Store the value in AWS Secrets Manager (an admin with write access to
   the account does this; the controller can only read):
   ```bash
   aws secretsmanager create-secret --region us-west-2 \
     --name jenkins/<name> --secret-string file://<file>
   ```
   Write the value to a file with mode 0600 first, and delete the file
   afterwards, so it does not land in your shell history. To change an
   existing secret, use `put-secret-value --secret-id jenkins/<name>`.
2. Add the credential to `casc/credentials.yaml` with
   `${jenkins/<name>}` as the secret value and a fixed `id`. Jobs and
   Jenkinsfiles refer to credentials by `id`, so never change an
   existing one.
3. Deploy. Jenkins reads secrets only at startup, so a changed secret
   value also needs a deploy or restart.

### Plugins

Add or change a line in `plugins.txt` (`name:version`). Dependencies are
resolved automatically. Removing a line does **not** uninstall the plugin;
remove it by hand on the controller (`/var/lib/jenkins/plugins/<name>.jpi`)
while Jenkins is stopped.

### Agent templates (`casc/clouds.yaml`)

Templates select AMIs by name pattern and the tags `BuildType=production`
and `JenkinsBuilderAmi=True`. New AMIs from the `AMI Builder` job are
picked up automatically. To add an OS, copy a template, change
`description`, `labelString`, the AMI name filter, `type`, `remoteAdmin`
and `remoteFS`, and build the AMI (`jenkins-amis.pkr.hcl`). Keep subnet,
security group and instance profile values as `${CASC_...}` references.

### A new per-controller setting

Add `CASC_<NAME>=` to `deploy/casc.env.example` and refer to it as
`${CASC_<NAME>}` in the YAML. Before deploying, set it in
`/etc/jenkins/casc.env` on **every** controller, then restart. Changes to
`casc.env` need a full restart; reloading the configuration is not enough.
`apply-config.sh` refuses to run while any listed variable is empty.

### Script approvals

`security.scriptApproval.approvedSignatures` in `casc/jenkins.yaml` is the
complete list of approved signatures; anything approved in the UI is
removed at the next deploy. Pipelines run in the Groovy sandbox. If a
build fails with `Scripts not permitted to use ...`, prefer changing the
pipeline. Add a signature only if it cannot read files on, or run code
in, the controller, and say why in the pull request.

## What must never be committed

- Secret values of any kind: passwords, tokens, private keys, the OAuth
  client secret. Use `${jenkins/<name>}` references to Secrets Manager.
- AWS account IDs, subnet IDs, security group IDs, instance profile ARNs.
  Use `${CASC_...}` variables.
- Exports of the running configuration (Configuration as Code → Download)
  or copies of `/var/lib/jenkins`. They can contain encrypted secrets
  that the controller can decrypt.

If one of these is committed by mistake, treat the secret as exposed and
rotate it at its source, even after removing the commit.

## Troubleshooting and rollback

**Jenkins does not come up after a deploy.** Find the first error:

```bash
sudo journalctl -u jenkins -b --no-pager \
  | grep -n -E 'ConfiguratorException|Failed ConfigurationAsCode.init|SEVERE' | head
```

| Message | Usual cause |
|---|---|
| `Source '...' is not supported by any registered configuration fetcher or does not exist` | `CASC_JENKINS_CONFIG` points at a path that does not exist |
| `UnknownAttributesException` / `Invalid configuration elements` | A YAML key that the installed plugin version does not support |
| A `${...}` value left unresolved, or `AccessDenied` from Secrets Manager | A missing secret or `CASC_*` variable, or an IAM problem |
| `jobs: Failed to execute script` | An error in a Job DSL file; the `script:<line>` frame gives the line |
| `start operation timed out` | Startup took longer than systemd allows; raise `TimeoutStartSec` in the override |

Warnings about `Jenkins.instance is missing` are a side effect of a failed
startup, not the cause. If the systemd override sets
`LogLevelMax=4`, INFO messages are left out of the journal (JCasC errors
are WARNING or SEVERE and still appear); Manage Jenkins → System Log
shows everything.

**Roll back** by deploying the last good commit, which is still on
`master`:

```bash
cat /var/lib/jenkins/casc-applied-commit     # what is deployed now
# deploy the previous good commit with the steps in "Deploying a change"
```

Then revert the bad commit on `master` with a pull request, so the next
deploy does not bring it back.

If Jenkins cannot start at all and you need it back immediately, stop
Jenkins, remove the `CASC_JENKINS_CONFIG` line from the systemd override
(`sudo systemctl edit jenkins`), run `sudo systemctl daemon-reload`, and
start Jenkins. It then starts with the configuration it saved last time.
Put the line back once the fix is deployed.
