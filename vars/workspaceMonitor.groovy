/*
 * Runs hourly: looks for workspaces that are still locked by a build that has finished, which makes later
 * builds get @2, @3, ... copies. It lists them, goes unstable and tells Slack; RELEASE also unlocks them.
 * Needs the library to be trusted: the locks are only reachable through Jenkins' internals.
 */

import groovy.transform.Field
import hudson.slaves.WorkspaceList
import jenkins.model.Jenkins

// A build that has just finished can still be letting go of its workspace
@Field final long GRACE_MILLIS = 5 * 60 * 1000

def call() {
  pipeline {
    // Everything happens on the controller, so no executor is needed
    agent none
    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '48'))
      timeout(time: 10, unit: 'MINUTES')
      skipDefaultCheckout()
    }
    triggers {
      cron('H * * * *')
    }
    parameters {
      booleanParam(name: 'RELEASE', defaultValue: false, description: 'Unlock the workspaces that are found.')
    }
    stages {
      stage('Check workspaces') {
        steps {
          script {
            checkWorkspaces(params.RELEASE?.toString() == 'true')
          }
        }
      }
    }
  }
}

void checkWorkspaces(boolean release) {
  List stale = staleLocks(release)
  if (!stale) {
    echo 'No workspace is locked by a finished build'
    return
  }
  String list = stale.join('\n')
  echo "${release ? 'Unlocked' : 'Locked by a finished build'}:\n${list}"
  currentBuild.description = list.replace('\n', '<br>')
  if (release) {
    return
  }
  unstable("${stale.size()} workspaces are locked by finished builds")
  // Only new findings are announced, not the same ones every hour
  if (currentBuild.previousBuild?.description != currentBuild.description) {
    slackSend color: 'warning',
        message: "${env.JOB_NAME}: ${stale.size()} workspaces locked by finished builds (<${env.BUILD_URL}|Open>)\n${list}"
  }
}

/** A line for each workspace lock whose build is over, unlocking it if `release` is set. */
@NonCPS
List staleLocks(boolean release) {
  def inUse = WorkspaceList.getDeclaredField('inUse')
  inUse.accessible = true
  List stale = []
  for (computer in Jenkins.get().computers) {
    def locks = computer.workspaceList
    for (entry in new ArrayList(inUse.get(locks).values())) {
      Map holder = holderBuild(entry.holder.name)
      if (holder == null) {
        continue
      }
      def build = Jenkins.get().getItemByFullName(holder.job)?.getBuildByNumber(holder.number)
      // A build that is no longer there has finished too
      if (build != null && (build.isBuilding() ||
          System.currentTimeMillis() - build.startTimeInMillis - build.duration < GRACE_MILLIS)) {
        continue
      }
      stale << "${computer.name}: ${entry.path.remote} (${holder.job} #${holder.number})".toString()
      if (release) {
        locks._release(entry.path)
      }
    }
  }
  return stale.sort()
}

/** The build named in the thread holding a lock, or null if a pipeline step doesn't hold it. */
@NonCPS
Map holderBuild(String thread) {
  def m = thread =~ /context=CpsStepContext\[\d+:\w+\]:(.+)#(\d+)\}/
  return m.find() ? [job: m.group(1), number: m.group(2) as int] : null
}
