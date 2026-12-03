/*
 * The platform jobs the BuildMulti jobs start, and how they start them: queued with parameters and
 * a pinned commit, followed until they finish, and retried as MultiJob does on a known failure.
 */

import groovy.transform.Field
import hudson.model.Action
import hudson.model.BooleanParameterDefinition
import hudson.model.Cause
import hudson.model.CauseAction
import hudson.model.Job
import hudson.model.ParameterDefinition
import hudson.model.ParameterValue
import hudson.model.ParametersAction
import hudson.model.ParametersDefinitionProperty
import hudson.model.Queue
import hudson.model.Result
import hudson.model.Run
import hudson.model.StringParameterValue
import hudson.plugins.git.RevisionParameterAction
import java.util.regex.Pattern
import jenkins.model.Jenkins
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

/*
 * One row per platform job, in the BuildMulti jobs' order. `name` is the MultiJob alias, or the
 * job's name without one; `params` go to the job in every BuildMulti job. `pr`, `all` and `choice`
 * hold what BuildMulti-PR, BuildMulti-All and BuildMulti-Choice do differently; a row without one
 * isn't built by that job.
 *  - params: added to the row's;
 *  - retries: how often a known failure is retried, 1 by default;
 *  - pin: false to start the job without the pinned commit (All and Choice);
 *  - cause: false to leave out UPSTREAM_BUILD_CAUSE (All and Choice);
 *  - alias: the name in Choice's add-on table;
 *  - noJob: offered in Choice, but there is no job to start;
 *  - bare: only the ghprb parameters and no pinned commit (PR);
 *  - noRevision: the PR as ghprbPullId instead of Revision (PR);
 *  - onlyOn, notOn: the target branches it is built for (PR).
 */
@Field final List PLATFORMS = [
  [name: 'android-arm-docker', job: 'android-arm-docker', pr: [:], all: [:], choice: [pin: false]],
  [name: 'android-arm64-docker', job: 'android-arm64-docker', pr: [:], all: [:], choice: [pin: false, cause: false]],
  [name: 'android-x86-docker', job: 'android-x86-docker', pr: [bare: true], all: [:], choice: [pin: false]],
  [name: 'FreeBSD', job: 'FreeBSD', all: [pin: false, cause: false],
   choice: [params: [UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'false']]],
  [name: 'LINUX-64-GL-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gl', PLATFORM: 'Linux_x86_64', FILTER_TESTS: '-TestNetwork.PingHost', BUILD_BINARY_ADDONS: 'false'],
   pr: [params: [RUN_TESTS: 'true']], all: [:], choice: [:]],
  [name: 'LINUX-64-GLES-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gles', PLATFORM: 'Linux_x86_64', FILTER_TESTS: '-TestNetwork.PingHost', BUILD_BINARY_ADDONS: 'false'],
   pr: [params: [RUN_TESTS: 'true']], all: [:], choice: [:]],
  [name: 'LINUX-arm-GLES', job: 'LINUX',
   params: [RENDER_SYSTEM: 'gles', BUILD_HOST: 'arm-linux-gnueabihf', CORE_PLATFORM_NAME: 'wayland gbm'],
   pr: [:], all: [:], choice: [pin: false, retries: 0, params: [BUILD_BINARY_ADDONS: 'false']]],
  [name: 'LINUX-aarch64-GLES-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gles', PLATFORM: 'Linux_arm64', BUILD_BINARY_ADDONS: 'false'],
   pr: [:], all: [:], choice: [pin: false]],
  [name: 'IOS-ARM64', job: 'IOS-ARM64', pr: [retries: 2], all: [:], choice: [alias: 'iOS-ARM64']],
  [name: 'TVOS', job: 'TVOS', pr: [retries: 2], all: [:], choice: [pin: false]],
  [name: 'OSX-64', job: 'OSX-64', pr: [retries: 2], all: [:], choice: [:]],
  [name: 'OSX-ARM64', job: 'OSX-ARM64', pr: [retries: 2], all: [:], choice: [:]],
  [name: 'WIN-32', job: 'WIN-32', pr: [notOn: 'master'], all: [:], choice: [:]],
  [name: 'WIN-64', job: 'WIN-64', pr: [:], all: [pin: false], choice: [pin: false]],
  [name: 'WIN-ARM64', job: 'WIN-ARM64', pr: [onlyOn: 'master'], all: [pin: false], choice: [pin: false]],
  [name: 'WIN-UWP-32', job: 'WIN-UWP-32', choice: [:]],
  [name: 'WIN-UWP-64', job: 'WIN-UWP-64', pr: [:], all: [:], choice: [:]],
  [name: 'WIN-UWP-ARM', job: 'WIN-UWP-ARM', choice: [:]],
  [name: 'wasm', job: 'wasm', all: [:], choice: [noJob: true]],
  [name: 'webos-docker', job: 'webos-docker', pr: [noRevision: true, params: [qualityGateThreshold: '2']], all: [:],
   choice: [pin: false]],
]

/** The rows a BuildMulti job builds, each with its own settings for that job merged in. */
@NonCPS
List forMode(String mode) {
  return PLATFORMS.findAll { it[mode] != null }.collect { row ->
    Map settings = row[mode]
    Map p = [name: row.name, job: row.job]
    p.putAll(settings.findAll { k, v -> k != 'params' })
    p.params = (row.params ?: [:]) + (settings.params ?: [:])
    return p
  }
}

/**
 * Starts a platform job, waits for it, and retries it as MultiJob does on a known failure. Returns
 * its result and its last run.
 *
 * `report`, if given, is called with each change: status (IN_PROGRESS or COMPLETED), result,
 * title, url and runId, and `done` once the job has finished normally. `repin`, if given, returns
 * the commit to retry on when the pinned one can no longer be fetched.
 */
Map run(Map p, Map params, String pin, int retries, List rules, Closure report, Closure repin) {
  Long itemId = null
  String runId = null
  int attempt = 0
  try {
    while (true) {
      itemId = schedule(p.job, params, pin, currentBuild.rawBuild)
      runId = null
      Map s = [:]
      waitUntil(initialRecurrencePeriod: 5000, quiet: true) {
        s = queueState(itemId)
        return s.state != 'QUEUED'
      }
      if (s.state != 'STARTED') {
        echo "${p.name}: removed from the queue"
        notify(report, [status: 'COMPLETED', result: 'ABORTED', title: 'Removed from the queue', url: env.BUILD_URL])
        return [result: 'ABORTED', runId: null]
      }
      runId = s.id
      echo "${p.name}: started ${s.name} ${s.url}"
      notify(report, [status: 'IN_PROGRESS', title: s.name, url: s.url, runId: runId])
      waitUntil(initialRecurrencePeriod: 15000, quiet: true) {
        s = runState(runId)
        return !s.building
      }
      echo "${p.name}: ${s.name} finished with ${s.result}"
      // GitHub replaces a PR's merge commit whenever the target branch moves, so a job that queued
      // long enough can't fetch the one it was pinned to
      if (repin && s.result == 'FAILURE' && pin && attempt < retries && lostPin(runId, pin)) {
        attempt++
        pin = repin() ?: pin
        echo "${p.name}: merge commit replaced, retrying on ${pin.take(7)} (${attempt} of ${retries})"
        notify(report, [status: 'IN_PROGRESS', title: "${s.name}: merge commit replaced, retrying".toString(),
            url: s.url, runId: runId])
        continue
      }
      if (s.result in ['UNSTABLE', 'FAILURE'] && isKnownFailure(runId, rules)) {
        if (attempt < retries) {
          attempt++
          echo "${p.name}: known failure, retrying (${attempt} of ${retries})"
          notify(report, [status: 'IN_PROGRESS', title: "${s.name}: ${s.result}, retrying".toString(), url: s.url,
              runId: runId])
          continue
        }
        echo "${p.name}: known failure, no retries left"
      }
      notify(report, [status: 'COMPLETED', result: s.result, title: "${s.name}: ${s.result}".toString(), url: s.url,
          runId: runId, done: true])
      return [result: s.result, runId: runId]
    }
  } catch (FlowInterruptedException e) {
    stop(itemId, runId)
    notify(report, [status: 'COMPLETED', result: 'ABORTED', title: 'Cancelled', url: env.BUILD_URL, runId: runId])
    throw e
  }
}

/** MultiJob's build result: FAILURE if any job did worse than UNSTABLE. */
@NonCPS
String combined(Collection results) {
  if (results.any { !(it in ['SUCCESS', 'UNSTABLE']) }) {
    return 'FAILURE'
  }
  return results.contains('UNSTABLE') ? 'UNSTABLE' : 'SUCCESS'
}

void notify(Closure report, Map event) {
  if (report) {
    report(event)
  }
}

/////////////////////////////
// Jenkins API calls, outside CPS

/** Queues a platform build as MultiJob does: declared defaults, safe overrides, pinned commit. */
@NonCPS
Long schedule(String jobName, Map params, String pin, Run upstream) {
  Job job = Jenkins.get().getItemByFullName(jobName, Job)
  if (job == null) {
    throw new IllegalStateException("job ${jobName} not found")
  }
  ParametersDefinitionProperty definitions = job.getProperty(ParametersDefinitionProperty)
  List values = parameterValues(definitions?.parameterDefinitions ?: [], params)

  List<Action> actions = [
    new ParametersAction(values, params.keySet()),
    new CauseAction(new Cause.UpstreamCause(upstream)),
  ]
  if (pin) {
    actions.add(new RevisionParameterAction(pin))
  }
  def result = Queue.getInstance().schedule2((Queue.Task) job, 0, actions)
  if (result.item == null) {
    throw new IllegalStateException("${jobName} was refused by the queue")
  }
  return result.item.id
}

/**
 * The job's declared defaults, overridden by the given values. A boolean parameter gets a boolean,
 * and everything else a string, unchecked against the job's choices, as MultiJob passes it.
 */
@NonCPS
List<ParameterValue> parameterValues(List<ParameterDefinition> definitions, Map params) {
  Map values = [:]
  definitions.each { d ->
    def value = d.defaultParameterValue
    if (value != null) {
      values[d.name] = value
    }
  }
  params.each { k, v ->
    def d = definitions.find { it.name == k }
    values[k] = d instanceof BooleanParameterDefinition ? d.createValue(v.toString()) :
        new StringParameterValue(k, v.toString())
  }
  return new ArrayList(values.values())
}

@NonCPS
Map queueState(Long itemId) {
  def item = Queue.getInstance().getItem(itemId)
  if (item == null) {
    return [state: 'LOST']
  }
  if (item instanceof Queue.LeftItem) {
    if (item.isCancelled()) {
      return [state: 'CANCELLED']
    }
    Run run = item.getExecutable() as Run
    if (run == null) {
      return [state: 'QUEUED']
    }
    return [state: 'STARTED', id: run.externalizableId, url: run.absoluteUrl, name: run.fullDisplayName]
  }
  return [state: 'QUEUED']
}

@NonCPS
Map runState(String runId) {
  Run run = Run.fromExternalizableId(runId)
  return [building: run.isBuilding(), result: run.result?.toString() ?: 'FAILURE', url: run.absoluteUrl,
          name: run.fullDisplayName]
}

/** The retry rules, one regular expression per line. A blank line would match every log. */
@NonCPS
List<String> retryRules(String text) {
  return text.readLines().findAll { !it.isEmpty() }
}

/** MultiJob's retry rule: a line of the log matches one of the failure rules. */
@NonCPS
boolean isKnownFailure(String runId, List<String> rules) {
  Run run = Run.fromExternalizableId(runId)
  BufferedReader reader = new BufferedReader(run.logReader)
  try {
    return matchesAny(reader, rules)
  } finally {
    reader.close()
  }
}

/** The run's checkout failed because its pinned commit could not be fetched. */
@NonCPS
boolean lostPin(String runId, String pin) {
  Run run = Run.fromExternalizableId(runId)
  BufferedReader reader = new BufferedReader(run.logReader)
  try {
    return matchesAny(reader, [checkoutFailure(pin)])
  } finally {
    reader.close()
  }
}

/** The git plugin's error when the pinned commit is missing. */
@NonCPS
String checkoutFailure(String pin) {
  return Pattern.quote("rev-parse ${pin}^{commit}\" returned status code 128")
}

@NonCPS
boolean matchesAny(BufferedReader log, List<String> rules) {
  List<Pattern> patterns = rules.collect { Pattern.compile(it) }
  String line
  while ((line = log.readLine()) != null) {
    if (patterns.any { it.matcher(line).find() }) {
      return true
    }
  }
  return false
}

@NonCPS
void stop(Long itemId, String runId) {
  Run run = runId ? Run.fromExternalizableId(runId) : null
  if (run == null && itemId != null) {
    def item = Queue.getInstance().getItem(itemId)
    if (item instanceof Queue.LeftItem) {
      // Started since the queue was last polled
      run = item.getExecutable() as Run
    } else if (item != null) {
      Queue.getInstance().cancel(item)
    }
  }
  if (run?.isBuilding()) {
    def executor = run.getExecutor()
    if (executor) {
      executor.interrupt(Result.ABORTED)
    } else if (run.respondsTo('doStop')) {
      run.doStop()
    }
  }
}
