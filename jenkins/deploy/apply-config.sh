#!/usr/bin/env bash
#
# Apply a reviewed commit of the Jenkins configuration in
# open-mpi/ompi-scripts (jenkins/casc, jenkins/jobs, jenkins/plugins.txt)
# to this controller.
#
# DRAFT, not yet tested in staging.
#
# Usage:
#   sudo jenkins/deploy/apply-config.sh <commit-sha>
#
# What it does:
#   1. Fetches open-mpi/ompi-scripts anonymously over HTTPS.
#   2. Refuses any commit that is not on the configured branch (master by
#      default), so PR branches and forks can never be applied to
#      production. Staging may set another source in
#      /etc/jenkins/casc-source.env; production refuses one.
#   3. Checks that every variable in casc.env.example is set in
#      /etc/jenkins/casc.env.
#   4. Shows the diff against the currently applied commit and asks for
#      confirmation.
#   5. Stops Jenkins, installs the pinned plugins, copies the config and Job
#      DSL scripts into place, records the commit, and starts Jenkins.
#
# Before running: put Jenkins in quiet mode (Manage Jenkins -> Prepare for
# Shutdown) and let running builds finish. Stopping Jenkins aborts them.
#
# Plugins not in plugins.txt are NOT removed. Remove them by hand.

set -euo pipefail

# Config source. Production uses the defaults: open-mpi/ompi-scripts, branch
# master. A staging or migration controller may test unmerged config by
# setting CASC_SOURCE_REPO and CASC_SOURCE_BRANCH in this optional file.
SOURCE_FILE="/etc/jenkins/casc-source.env"
DEFAULT_REPO_URL="https://github.com/open-mpi/ompi-scripts.git"
DEFAULT_BRANCH="master"
PRODUCTION_CLOUD_NAME="ec2-Open MPI AWS Production"
if [[ -r "${SOURCE_FILE}" ]]; then
    # shellcheck disable=SC1090
    . "${SOURCE_FILE}"
fi
REPO_URL="${CASC_SOURCE_REPO:-${DEFAULT_REPO_URL}}"
BRANCH="${CASC_SOURCE_BRANCH:-${DEFAULT_BRANCH}}"

JENKINS_HOME="/var/lib/jenkins"
SRC_DIR="${JENKINS_HOME}/casc-src"
CASC_DIR="${JENKINS_HOME}/casc"
JOBS_DIR="${JENKINS_HOME}/casc-jobs"
APPLIED_FILE="${JENKINS_HOME}/casc-applied-commit"
ENV_FILE="/etc/jenkins/casc.env"
JENKINS_WAR="/usr/share/java/jenkins.war"
PLUGIN_MANAGER_JAR="/opt/jenkins-plugin-manager/jenkins-plugin-manager.jar"

die() {
    echo "ERROR: $*" >&2
    exit 1
}

[[ ${EUID} -eq 0 ]] || die "run with sudo"
[[ $# -eq 1 ]] || die "usage: $0 <commit-sha>"
commit="$1"
[[ "${commit}" =~ ^[0-9a-f]{7,40}$ ]] || die "commit must be a hex SHA"
[[ -r "${ENV_FILE}" ]] || die "${ENV_FILE} not found"
[[ -r "${PLUGIN_MANAGER_JAR}" ]] || die "${PLUGIN_MANAGER_JAR} not found"

# A non-default config source is for staging only. Refuse it on any
# controller configured with the production EC2 cloud name.
if [[ "${REPO_URL}" != "${DEFAULT_REPO_URL}" || "${BRANCH}" != "${DEFAULT_BRANCH}" ]]; then
    cloud_name="$(set -a; . "${ENV_FILE}"; echo "${CASC_EC2_CLOUD_NAME:-}")"
    [[ "${cloud_name}" != "${PRODUCTION_CLOUD_NAME}" ]] \
        || die "non-default config source (${REPO_URL} ${BRANCH}) is not allowed on the production controller"
    echo "WARNING: applying from ${REPO_URL} branch ${BRANCH} (staging source)"
fi

# 1. Fetch.
if [[ ! -d "${SRC_DIR}/.git" ]]; then
    sudo -u jenkins git clone --quiet "${REPO_URL}" "${SRC_DIR}"
fi
sudo -u jenkins git -C "${SRC_DIR}" remote set-url origin "${REPO_URL}"
sudo -u jenkins git -C "${SRC_DIR}" fetch --quiet origin "${BRANCH}"
commit="$(sudo -u jenkins git -C "${SRC_DIR}" rev-parse --verify "${commit}^{commit}")" \
    || die "commit not found"

# 2. Only commits on the configured branch.
sudo -u jenkins git -C "${SRC_DIR}" merge-base --is-ancestor "${commit}" "origin/${BRANCH}" \
    || die "${commit} is not on ${BRANCH}"

# 3. Every required variable is set.
required="$(sudo -u jenkins git -C "${SRC_DIR}" show "${commit}:jenkins/deploy/casc.env.example" \
    | sed -n -E 's/^([A-Z][A-Z0-9_]*)=.*/\1/p')"
missing="$(
    set -a
    # shellcheck disable=SC1090
    . "${ENV_FILE}"
    set +a
    for name in ${required}; do
        [[ -n "${!name:-}" ]] || echo "${name}"
    done
)"
[[ -z "${missing}" ]] || die "unset in ${ENV_FILE}: ${missing//$'\n'/ }"

# 4. Show what changes, and confirm.
paths=(jenkins/casc jenkins/jobs jenkins/plugins.txt)
previous=""
[[ -r "${APPLIED_FILE}" ]] && previous="$(cat "${APPLIED_FILE}")"
if [[ -n "${previous}" ]]; then
    echo "Currently applied: ${previous}"
    sudo -u jenkins git -C "${SRC_DIR}" --no-pager diff --stat "${previous}" "${commit}" -- "${paths[@]}"
    sudo -u jenkins git -C "${SRC_DIR}" --no-pager diff "${previous}" "${commit}" -- "${paths[@]}"
else
    echo "No previously applied commit recorded (first apply)."
fi
echo
echo "About to apply ${commit}. Jenkins will be stopped and restarted."
read -r -p "Continue? [y/N] " answer
[[ "${answer}" == "y" || "${answer}" == "Y" ]] || die "aborted"

# 5. Apply.
staging="$(mktemp -d)"
trap 'rm -rf "${staging}"' EXIT
sudo -u jenkins git -C "${SRC_DIR}" archive "${commit}" "${paths[@]}" | tar -x -C "${staging}"
chown -R jenkins:jenkins ${staging}

systemctl stop jenkins

sudo -u jenkins java -jar "${PLUGIN_MANAGER_JAR}" \
    --war "${JENKINS_WAR}" \
    --plugin-file "${staging}/jenkins/plugins.txt" \
    --plugin-download-directory "${JENKINS_HOME}/plugins"

install -d -o jenkins -g jenkins -m 0755 "${CASC_DIR}" "${JOBS_DIR}"
rsync -a --delete --chown=jenkins:jenkins "${staging}/jenkins/casc/" "${CASC_DIR}/"
rsync -a --delete --chown=jenkins:jenkins "${staging}/jenkins/jobs/" "${JOBS_DIR}/"
echo "${commit}" > "${APPLIED_FILE}"
chown jenkins:jenkins "${APPLIED_FILE}"

systemctl start jenkins
echo "Applied ${commit}. Follow the log with: journalctl -u jenkins -f"
