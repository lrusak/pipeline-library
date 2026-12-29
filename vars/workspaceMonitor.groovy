/*
 * Runs hourly: looks for workspaces that are still locked by a build that has finished, which makes later
 * builds get @2, @3, ... copies. It lists them, goes unstable and tells Slack; RELEASE also unlocks them.
 * Needs the library to be trusted: the locks are only reachable through Jenkins' internals.
 */

import groovy.transform.Field
import hudson.slaves.WorkspaceList
import jenkins.model.Jenkins
import org.jenkinsci.plugins.workflow.actions.WorkspaceAction
import org.jenkinsci.plugins.workflow.flow.FlowExecutionList
import org.jenkinsci.plugins.workflow.graph.FlowGraphWalker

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
  Map locks = workspaceLocks(release)
  List stale = locks.stale
  // Shows that the check sees the locks at all, also when none of them is stale
  echo "${locks.running} locks held by running or just finished builds, ${stale.size()} by finished ones, " +
      "${locks.unknown.size()} by something else"
  locks.unknown.each { echo "Not checked: ${it}" }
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

/**
 * The workspace locks: a line for each whose build is over (`stale`, unlocked if `release` is set), how many
 * are `running`, and a line for each held by anything but a pipeline step (`unknown`).
 * A `node` step's lock names its build. A `ws` step's doesn't, so it is stale if no running build uses it.
 */
@NonCPS
Map workspaceLocks(boolean release) {
  def inUse = WorkspaceList.getDeclaredField('inUse')
  inUse.accessible = true
  List stale = []
  List unknown = []
  int runningLocks = 0
  for (computer in Jenkins.get().computers) {
    def locks = computer.workspaceList
    for (entry in new ArrayList(inUse.get(locks).values())) {
      String thread = entry.holder.name
      String owner
      boolean running
      if (thread.startsWith('CpsVmExecutorService')) {
        owner = 'ws step, no running build'
        // A new lock may not be recorded by its build yet
        running = System.currentTimeMillis() - entry.time < GRACE_MILLIS ||
            workspacesOfRunningBuilds().contains("${computer.name}:${entry.path.remote}".toString()) ||
            !inUse.get(locks).containsValue(entry)
      } else {
        Map holder = holderBuild(thread)
        if (holder == null) {
          unknown << "${computer.name}: ${entry.path.remote} (${thread})".toString()
          continue
        }
        owner = "${holder.job} #${holder.number}"
        def build = Jenkins.get().getItemByFullName(holder.job)?.getBuildByNumber(holder.number)
        // A build that is no longer there has finished too
        running = build != null && (build.isBuilding() ||
            System.currentTimeMillis() - build.startTimeInMillis - build.duration < GRACE_MILLIS)
      }
      if (running) {
        runningLocks++
        continue
      }
      stale << "${computer.name}: ${entry.path.remote} (${owner})".toString()
      if (release) {
        locks._release(entry.path)
      }
    }
  }
  return [stale: stale.sort(), running: runningLocks, unknown: unknown.sort()]
}

/** "node:path" of every workspace that a build which is still running has taken. */
@NonCPS
Set workspacesOfRunningBuilds() {
  Set used = new HashSet()
  for (execution in FlowExecutionList.get()) {
    // A build Jenkins has marked completed can still be listed
    if (!execution.owner.executable.isBuilding()) {
      continue
    }
    for (flowNode in new FlowGraphWalker(execution)) {
      def action = flowNode.getAction(WorkspaceAction)
      if (action != null) {
        used << "${action.node}:${action.path}".toString()
      }
    }
  }
  return used
}

/** The build named in the thread holding a lock, or null if a pipeline step doesn't hold it. */
@NonCPS
Map holderBuild(String thread) {
  def m = thread =~ /context=CpsStepContext\[\d+:\w+\]:(.+)#(\d+)\}/
  return m.find() ? [job: m.group(1), number: m.group(2) as int] : null
}
