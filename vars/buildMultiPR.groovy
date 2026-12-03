/*
 * Builds an xbmc/xbmc pull request on every platform the way the freestyle BuildMulti-PR job does:
 * the same skip rules, pre-checks, clang-format diffs, platform jobs and parameters, retries,
 * review comments and Slack messages. Results are reported as one GitHub check per platform and
 * a summary check.
 *
 * Run by a multibranch job over xbmc/xbmc's pull requests. With `authors`, it builds only pull
 * requests whose head commit is by one of them; BuildMulti-PR skips the same authors.
 */

import groovy.transform.Field
import hudson.model.Action
import hudson.model.Cause
import hudson.model.CauseAction
import hudson.model.Job
import hudson.model.ParametersAction
import hudson.model.ParameterDefinition
import hudson.model.ParameterValue
import hudson.model.ParametersDefinitionProperty
import hudson.model.Queue
import hudson.model.Result
import hudson.model.Run
import hudson.model.SimpleParameterDefinition
import hudson.model.StringParameterValue
import hudson.plugins.git.RevisionParameterAction
import java.util.regex.Pattern
import jenkins.model.Jenkins
import org.jenkinsci.plugins.github_branch_source.Connector
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.kohsuke.github.GHCheckRun
import org.kohsuke.github.GHCheckRunBuilder
import org.kohsuke.github.GHIssueState
import org.kohsuke.github.GHPullRequest
import org.kohsuke.github.GHPullRequestReviewBuilder
import org.kohsuke.github.GHPullRequestReviewEvent
import org.kohsuke.github.GHPullRequestReviewState
import org.kohsuke.github.GHRepository
import org.kohsuke.github.GitHub

@Field final String GITHUB_APP_ID = 'github-app-xbmc'
// BuildMulti-PR posts as jenkins4kodi, this job as the GitHub App
@Field final List BOT_LOGINS = ['jenkins4kodi', 'jenkins-xbmc[bot]']
@Field final String SUMMARY_CHECK = 'BuildMulti-PR'
// The PR head the checks are on, and each check's run id once created
@Field String headSha = null
@Field Map checkRuns = [:]
@Field Set finishedChecks = []

// BuildMulti-PR's ghprb trigger settings
@Field final List SKIP_LABELS = ['No-Jenkins', 'No Jenkins', 'Jenkins: Ignore', 'Stale']
@Field final List SKIP_TARGETS = ['Dharma', 'Eden', 'Eden-ATV2-iOS5', 'Frodo', 'Frodo-ATV2-iOS6', 'Gotham',
    'Gotham_ios8', 'Helix', 'Helix-Android-x86', 'Isengard', 'Isengard-iOS9', 'Jarvis', 'Krypton', 'Leia',
    'Matrix', 'Nexus', 'Omega']
@Field final String SKIP_PHRASE = '.*\\[skip\\W+ci\\].*'
@Field final List EXCLUDED_PATHS = ['\\.clang-format', '\\.gitignore', '\\.github/.*', '.*/\\.clang-format',
    '.*/\\.gitignore', 'addons/.*', 'docs/.*', 'README\\.md', '.*/README\\.md', 'system/.*\\.xml',
    'system/shaders/.*', 'xbmc/*\\.dox']

// BuildMulti-PR's enabled phase jobs, in its order. Its conditions on Leia, Nexus and Omega always
// hold, as PRs to those branches are skipped.
@Field final Map PR_PARAMS = [GITHUB_REPO: 'xbmc', UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'false']
@Field final List PLATFORMS = [
  [name: 'android-arm-docker', job: 'android-arm-docker'],
  [name: 'android-arm64-docker', job: 'android-arm64-docker'],
  // Gets only BuildMulti-PR's own parameters and no pinned commit
  [name: 'android-x86-docker', job: 'android-x86-docker', bare: true],
  [name: 'LINUX-64-GL-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gl', PLATFORM: 'Linux_x86_64', RUN_TESTS: 'true', FILTER_TESTS: '-TestNetwork.PingHost']],
  [name: 'LINUX-64-GLES-docker', job: 'linux-docker',
   params: [RENDERSYSTEM: 'gles', PLATFORM: 'Linux_x86_64', RUN_TESTS: 'true', FILTER_TESTS: '-TestNetwork.PingHost']],
  [name: 'LINUX-arm-GLES', job: 'LINUX',
   params: [RENDER_SYSTEM: 'gles', BUILD_HOST: 'arm-linux-gnueabihf', CORE_PLATFORM_NAME: 'wayland gbm']],
  [name: 'LINUX-aarch64-GLES-docker', job: 'linux-docker', params: [RENDERSYSTEM: 'gles', PLATFORM: 'Linux_arm64']],
  [name: 'IOS-ARM64', job: 'IOS-ARM64', retries: 2],
  [name: 'TVOS', job: 'TVOS', retries: 2],
  [name: 'OSX-64', job: 'OSX-64', retries: 2],
  [name: 'OSX-ARM64', job: 'OSX-ARM64', retries: 2],
  [name: 'WIN-32', job: 'WIN-32', notOn: 'master'],
  [name: 'WIN-64', job: 'WIN-64'],
  [name: 'WIN-ARM64', job: 'WIN-ARM64', onlyOn: 'master'],
  [name: 'WIN-UWP-64', job: 'WIN-UWP-64'],
  // Gets the PR as ghprbPullId instead of Revision
  [name: 'webos-docker', job: 'webos-docker', noRevision: true, params: [qualityGateThreshold: '2']],
]

def call(Map config = [:]) {
  properties([
    disableConcurrentBuilds(abortPrevious: true),
    buildDiscarder(logRotator(daysToKeepStr: '21', numToKeepStr: '200')),
  ])

  int prId = env.CHANGE_ID as int
  Map pr = pullRequest(currentBuild.rawBuild, prId)
  String skip = skipReason(currentBuild.rawBuild, prId, pr, config.authors ?: [])
  if (skip) {
    echo skip
    currentBuild.result = 'NOT_BUILT'
    currentBuild.description = skip
    return
  }
  currentBuild.description = pr.title
  headSha = pr.head
  List platforms = platformsFor(pr.base)
  for (Map p : platforms) {
    check(p.name, 'QUEUED', null, 'Waiting for the build', env.BUILD_URL)
  }
  check(SUMMARY_CHECK, 'QUEUED', null, 'Waiting for a builder', env.BUILD_URL)

  Map built
  try {
    // The category BuildMulti-PR is in, so only one PR builds at a time across both jobs
    throttle(['BuildMulti']) {
      node('buildall') {
        timeout(time: 150, unit: 'MINUTES') {
          ws('workspace/BuildMulti-PR-pipeline') {
            check(SUMMARY_CHECK, 'IN_PROGRESS', null, 'Building', env.BUILD_URL)
            built = buildPR(prId, pr, platforms)
          }
        }
      }
    }
  } catch (Exception e) {
    finishChecks(platforms, 'CANCELLED', 'Cancelled')
    finishChecks([[name: SUMMARY_CHECK]], e instanceof FlowInterruptedException ? 'CANCELLED' : 'FAILURE',
        e instanceof FlowInterruptedException ? 'Cancelled' : "Build error: ${e.message}")
    throw e
  }
  String result = built.result
  if (result == 'NOT_BUILT') {
    finishChecks(platforms + [[name: SUMMARY_CHECK]], 'CANCELLED', built.reason)
    currentBuild.result = result
    return
  }
  finishChecks(platforms, 'CANCELLED', built.reason ?: 'Not built')

  reviewComments(currentBuild.rawBuild, prId).each { echo it }
  check(SUMMARY_CHECK, 'COMPLETED', result == 'SUCCESS' ? 'SUCCESS' : 'FAILURE',
      built.reason ?: summaryTitle(built.results), env.BUILD_URL)
  if (result != 'SUCCESS') {
    currentBuild.result = result
  }
  notifySlack(result, pr.title)
}

/** Builds the PR; the result, each platform's result, and why it stopped early, if it did. */
Map buildPR(int prId, Map pr, List platforms) {
  if (mergeableUnknown(currentBuild.rawBuild, prId)) {
    sleep 10
  }
  Map pre = preCheck(currentBuild.rawBuild, prId)
  pre.log.each { echo it }
  if (pre.result) {
    return [result: pre.result, results: [:], reason: pre.log.join('\n') ?: null]
  }

  String mergeSha = checkoutAndFormat(prId)
  currentBuild.displayName = "pr${prId}-${mergeSha.take(7)}-${env.BUILD_NUMBER}"
  Map changed = changedLines(sh(returnStdout: true, script: 'git diff -U0 --no-color --no-ext-diff HEAD~ HEAD'))

  Map ghprb = ghprbParams(prId, pr)
  List rules = retryRules(libraryResource('failures.txt'))
  Map results = [:]
  Map branches = [:]
  for (Map p : platforms) {
    Map platform = p
    branches[platform.name] = { results[platform.name] = runPlatform(platform, ghprb, mergeSha, prId, rules, changed) }
  }
  parallel branches
  return [result: combined(results.values()), results: results]
}

String checkoutAndFormat(int prId) {
  deleteDir()
  checkout([$class: 'GitSCM',
    branches: [[name: "origin/pr/${prId}/merge"]],
    userRemoteConfigs: [[url: 'https://github.com/xbmc/xbmc', credentialsId: GITHUB_APP_ID,
      refspec: "+refs/pull/${prId}/merge:refs/remotes/origin/pr/${prId}/merge"]],
    extensions: [
      [$class: 'CloneOption', shallow: false, noTags: false, reference: "${env.WORKSPACE}/../kodi", depth: 0,
       honorRefspec: true],
      [$class: 'PruneStaleBranch'],
    ]])
  withEnv(["ghprbPullId=${prId}"]) {
    sh(label: 'clang-format diffs', script: '''{ set +e; } 2>/dev/null
{ set +x; } 2>/dev/null

file=PR$ghprbPullId.diff
git-clang-format --diff HEAD~ HEAD > "$file"
if [ -f "$file" -a ! -s "$file" ] || [ "$(cat $file)" = "no modified files to format" ]
then
        rm "$file"
fi


i=0
for commit in $(git log --format=%H --no-merges --reverse HEAD~..HEAD)
do
        i=$((i+1))
        abbrev=$(git show --format="%h" -s "$commit")
        parent=$(git show --format="%P" -s "$commit")
        file=PR$ghprbPullId-$(printf %04d $i)-$abbrev-$(git show --format="%f" -s "$commit" | head -c 34).diff
        git-clang-format --diff "$parent" "$commit" -- xbmc > "$file"
        if [ -f "$file" -a ! -s "$file" ] || [ "$(cat $file)" = "no modified files to format" ]
        then
                rm "$file"
        fi
done
''')
  }
  archiveArtifacts artifacts: 'PR*.diff', allowEmptyArchive: true
  return sh(returnStdout: true, script: 'git rev-parse HEAD').trim()
}

/** Starts a platform job, waits for it, and retries it as MultiJob does on a known failure. */
String runPlatform(Map p, Map ghprb, String mergeSha, int prId, List rules, Map changed) {
  Map params = jobParams(p, ghprb, prId)
  String pin = p.bare ? null : mergeSha
  int retries = (p.retries ?: 1) as int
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
        check(p.name, 'COMPLETED', 'CANCELLED', 'Removed from the queue', env.BUILD_URL)
        return 'ABORTED'
      }
      runId = s.id
      echo "${p.name}: started ${s.name} ${s.url}"
      check(p.name, 'IN_PROGRESS', null, s.name, s.url)
      waitUntil(initialRecurrencePeriod: 15000, quiet: true) {
        s = runState(runId)
        return !s.building
      }
      echo "${p.name}: ${s.name} finished with ${s.result}"
      // GitHub replaces the merge commit whenever the target branch moves, so a job that queued
      // long enough can't fetch the one it was pinned to
      if (s.result == 'FAILURE' && pin && attempt < retries && lostPin(runId, pin)) {
        attempt++
        pin = mergeCommit(currentBuild.rawBuild, prId) ?: pin
        echo "${p.name}: merge commit replaced, retrying on ${pin.take(7)} (${attempt} of ${retries})"
        check(p.name, 'IN_PROGRESS', null, "${s.name}: merge commit replaced, retrying", s.url)
        continue
      }
      if (s.result in ['UNSTABLE', 'FAILURE'] && isKnownFailure(runId, rules)) {
        if (attempt < retries) {
          attempt++
          echo "${p.name}: known failure, retrying (${attempt} of ${retries})"
          check(p.name, 'IN_PROGRESS', null, "${s.name}: ${s.result}, retrying", s.url)
          continue
        }
        echo "${p.name}: known failure, no retries left"
      }
      List warnings = []
      try {
        warnings = newWarnings(issuesOf(runId), changed)
      } catch (Exception e) {
        echo "${p.name}: could not read the warnings: ${e}"
      }
      check(p.name, 'COMPLETED', conclusionOf(s.result), warningsTitle("${s.name}: ${s.result}", warnings), s.url,
          warningsSummary(warnings), warnings)
      return s.result
    }
  } catch (FlowInterruptedException e) {
    stop(itemId, runId)
    check(p.name, 'COMPLETED', 'CANCELLED', 'Cancelled', env.BUILD_URL)
    throw e
  }
}

void check(String name, String status, String conclusion, String title, String url) {
  check(name, status, conclusion, title, url, null, [])
}

/** Creates or updates the PR head's check of that name. A GitHub error never fails the build. */
void check(String name, String status, String conclusion, String title, String url, String summary,
    List warnings) {
  try {
    checkRuns[name] = publishCheck(currentBuild.rawBuild, checkRuns[name] as Long, name, headSha, status,
        conclusion, title, url, summary, warnings)
    if (status == 'COMPLETED') {
      finishedChecks.add(name)
    }
  } catch (Exception e) {
    echo "Could not publish check ${name}: ${e}"
    if (!warnings.isEmpty()) {
      // A rejected annotation must not leave the check unfinished
      check(name, status, conclusion, title, url, summary, [])
    }
  }
}

/** Completes the checks that haven't finished, such as those of platforms that never started. */
void finishChecks(List platforms, String conclusion, String title) {
  for (Map p : platforms) {
    if (!finishedChecks.contains(p.name)) {
      check(p.name, 'COMPLETED', conclusion, title, env.BUILD_URL)
    }
  }
}

/** The Slack plugin's messages for the results BuildMulti-PR notifies on. */
void notifySlack(String result, String title) {
  String previous = currentBuild.previousBuild?.result
  Map messages = [
    SUCCESS: [color: 'good', status: previous in ['UNSTABLE', 'FAILURE'] ? 'Back to normal' : 'Success'],
    UNSTABLE: [color: 'warning', status: 'Unstable'],
    FAILURE: [color: 'danger', status: previous == 'FAILURE' ? 'Still Failing' : 'Failure'],
  ]
  Map m = messages[result]
  if (!m) {
    return
  }
  String duration = currentBuild.durationString.replace(' and counting', '')
  slackSend color: m.color,
      message: "${env.JOB_NAME} - ${currentBuild.displayName} ${m.status} after ${duration} (<${env.BUILD_URL}|Open>)\n${title}"
}

@NonCPS
List platformsFor(String base) {
  return PLATFORMS.findAll { p -> (!p.onlyOn || p.onlyOn == base) && (!p.notOn || p.notOn != base) }
}

/** The ghprb parameters BuildMulti-PR has and MultiJob passes on to every platform job. */
@NonCPS
Map ghprbParams(int prId, Map pr) {
  return [
    sha1: "origin/pr/${prId}/merge".toString(),
    ghprbActualCommit: pr.head,
    ghprbActualCommitAuthor: pr.author,
    ghprbActualCommitAuthorEmail: pr.authorEmail,
    ghprbPullId: prId.toString(),
    ghprbTargetBranch: pr.base,
    ghprbSourceBranch: pr.source,
    ghprbPullAuthorLogin: pr.login,
    ghprbPullTitle: pr.title,
    ghprbPullLink: pr.url,
    ghprbGhRepository: 'xbmc/xbmc',
    BUILD_BINARY_ADDONS: 'false',
  ]
}

@NonCPS
Map jobParams(Map p, Map ghprb, int prId) {
  Map params = new LinkedHashMap(ghprb)
  if (!p.bare) {
    if (p.noRevision) {
      params.ghprbPullId = prId.toString()
    } else {
      params.Revision = "PR${prId}".toString()
    }
    params.putAll(PR_PARAMS)
    params.putAll(p.params ?: [:])
  }
  return params
}

/** A check's conclusion for a job result. UNSTABLE fails it, as it did the `default` status. */
@NonCPS
String conclusionOf(String result) {
  switch (result) {
    case 'SUCCESS':
      return 'SUCCESS'
    case 'ABORTED':
    case 'NOT_BUILT':
      return 'CANCELLED'
    default:
      return 'FAILURE'
  }
}

@NonCPS
String summaryTitle(Map results) {
  Map counts = results.values().countBy { it ?: 'UNKNOWN' }
  return counts.collect { k, v -> "${v} ${k.toLowerCase()}" }.join(', ') ?: 'No platform built'
}

/** The lines each file gained in `git diff -U0` output, as [first, last] ranges. */
@NonCPS
Map changedLines(String diff) {
  Map changed = [:]
  String file = null
  // Lines left in the current hunk, which are content even when they look like headers
  int remaining = 0
  diff.eachLine { line ->
    if (line.startsWith('\\')) {
      return
    }
    if (remaining > 0) {
      remaining--
      return
    }
    if (line.startsWith('+++ ')) {
      file = line == '+++ /dev/null' ? null : line.substring(4).replaceFirst('^b/', '')
      return
    }
    def hunk = line =~ /^@@ -\d+(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/
    if (hunk.find()) {
      int removed = hunk.group(1) != null ? hunk.group(1) as int : 1
      int start = hunk.group(2) as int
      int count = hunk.group(3) != null ? hunk.group(3) as int : 1
      remaining = removed + count
      if (file && count > 0) {
        changed.get(file, []).add([start, start + count - 1])
      }
    }
  }
  return changed
}

/** The issues on lines this PR added or changed, once per file, line and message. */
@NonCPS
List newWarnings(List issues, Map changed) {
  Map found = [:]
  issues.each { i ->
    String file = (i.file ?: '').replace('\\', '/')
    String path = changed.keySet().find { p -> file.equalsIgnoreCase(p) || file.toLowerCase().endsWith('/' + p.toLowerCase()) }
    int line = (i.line ?: 0) as int
    if (path && changed[path].any { r -> line >= r[0] && line <= r[1] }) {
      found.putIfAbsent("${path}:${line}:${i.message}".toString(), [path: path, line: line, message: i.message ?: ''])
    }
  }
  return found.values().sort { a, b -> a.path <=> b.path ?: a.line <=> b.line } as List
}

@NonCPS
String warningsTitle(String title, List warnings) {
  if (warnings.isEmpty()) {
    return title
  }
  return "${title}, ${warnings.size()} new warning${warnings.size() == 1 ? '' : 's'}".toString()
}

@NonCPS
String warningsSummary(List warnings) {
  if (warnings.isEmpty()) {
    return null
  }
  String listed = warnings.take(100).collect { w -> "- `${w.path}:${w.line}` ${w.message}" }.join('\n')
  if (warnings.size() > 100) {
    listed += "\n- and ${warnings.size() - 100} more"
  }
  return 'Warnings on lines this PR changed:\n\n' + listed
}

/** MultiJob's build result: FAILURE if any job did worse than UNSTABLE. */
@NonCPS
String combined(Collection results) {
  if (results.any { !(it in ['SUCCESS', 'UNSTABLE']) }) {
    return 'FAILURE'
  }
  return results.contains('UNSTABLE') ? 'UNSTABLE' : 'SUCCESS'
}

/** BuildMulti-PR's ghprb trigger rules, the author rule first. */
@NonCPS
String skipReason(Run build, int prId, Map pr, List authors) {
  if (authors && !authors.any { pr.author.equalsIgnoreCase(it) }) {
    return "Head commit by ${pr.author}, who is not in the authors built here"
  }
  if (pr.closed) {
    return "PR #${prId} is ${pr.merged ? 'merged' : 'closed'}, nothing to build"
  }
  if (SKIP_TARGETS.contains(pr.base)) {
    return "Target ${pr.base} is not built"
  }
  String label = pr.labels.find { SKIP_LABELS.contains(it) }
  if (label) {
    return "Labelled ${label}"
  }
  Pattern phrase = Pattern.compile(SKIP_PHRASE, Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
  if (phrase.matcher(pr.title).matches() || phrase.matcher(pr.body).matches()) {
    return 'Skip phrase'
  }
  List files = withRepo(build) { GHRepository repo -> repo.getPullRequest(prId).listFiles().toList()*.filename }
  if (!files.isEmpty() && files.every { f -> EXCLUDED_PATHS.any { f ==~ it } }) {
    return 'Only excluded paths changed'
  }
  return null
}

/////////////////////////////
// Jenkins and GitHub API calls, outside CPS

@NonCPS
def withRepo(Run build, Closure body) {
  def credentials = Connector.lookupScanCredentials(build.parent, 'https://api.github.com', GITHUB_APP_ID, 'xbmc')
  GitHub github = Connector.connect('https://api.github.com', credentials)
  try {
    return body(github.getRepository('xbmc/xbmc'))
  } finally {
    Connector.release(github)
  }
}

@NonCPS
Map pullRequest(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    GHPullRequest pr = repo.getPullRequest(prId)
    String head = pr.head.sha
    def author = repo.getCommit(head).commitShortInfo.author
    return [
      head: head,
      author: author.name,
      authorEmail: author.email,
      title: pr.title ?: '',
      body: pr.body ?: '',
      base: pr.base.ref,
      source: pr.head.ref,
      login: pr.user.login,
      url: pr.htmlUrl.toString(),
      labels: pr.labels*.name,
      closed: pr.state == GHIssueState.CLOSED,
      merged: pr.isMerged(),
    ]
  }
}

@NonCPS
boolean mergeableUnknown(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    GHPullRequest pr = repo.getPullRequest(prId)
    return !pr.isMerged() && pr.getMergeable() == null
  }
}

/** BuildMulti-PR's pre-SCM checks: closed PRs, merge conflicts, merge commits, Rebase needed. */
@NonCPS
Map preCheck(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    List log = []
    GHPullRequest pr = repo.getPullRequest(prId)
    if (pr.getState() == GHIssueState.CLOSED) {
      log.add("PR #${prId} is ${pr.isMerged() ? 'merged' : 'closed'}, nothing to build".toString())
      return [result: 'NOT_BUILT', log: log]
    }
    boolean conflicted = !pr.isMerged() && !pr.getMergeable()
    if (conflicted) {
      log.add('ERROR: This PR has merge conflicts')
    }
    int mergeCommits = pr.listCommits().toList().count { it.getParents().length >= 2 }
    if (mergeCommits) {
      log.add("ERROR: This PR contains ${mergeCommits} merge commit(s)".toString())
    } else if (!conflicted && pr.getLabels().any { it.getName() == 'Rebase needed' }) {
      String rebaseComment = '@' + pr.getUser().getLogin() + ' this needs a rebase'
      pr.listComments().toList().findAll { BOT_LOGINS.contains(it.getUser().getLogin()) && it.getBody() == rebaseComment }
          .each { it.delete() }
      pr.setLabels(*pr.getLabels().collect { it.getName() }.minus('Rebase needed'))
    }
    return [result: conflicted || mergeCommits ? 'ABORTED' : null, log: log]
  }
}

/** Creates a check run, or updates it when it already has an id; returns its id. */
@NonCPS
Long publishCheck(Run build, Long id, String name, String sha, String status, String conclusion, String title,
    String url, String summary, List warnings) {
  return withRepo(build) { GHRepository repo ->
    def builder = id == null ? repo.createCheckRun(name, sha) : repo.updateCheckRun(id)
    builder.withStatus(GHCheckRun.Status.valueOf(status))
    builder.withDetailsURL(url)
    if (conclusion) {
      builder.withConclusion(GHCheckRun.Conclusion.valueOf(conclusion))
      builder.withCompletedAt(new Date())
    }
    def output = new GHCheckRunBuilder.Output(title, summary ?: title)
    // GitHub takes at most 50 annotations per request
    warnings.take(50).each { w ->
      output.add(new GHCheckRunBuilder.Annotation(w.path, w.line as int, GHCheckRun.AnnotationLevel.WARNING,
          w.message ?: 'warning'))
    }
    builder.add(output)
    return builder.create().id
  }
}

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
 * The job's declared defaults, overridden by the given values. A value is created by the job's own
 * definition of it, so a boolean parameter gets a boolean; the rest are strings.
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
    values[k] = d instanceof SimpleParameterDefinition ? d.createValue(v.toString()) :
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

/** Every issue the Warnings plugin recorded on a run. */
@NonCPS
List issuesOf(String runId) {
  Run run = Run.fromExternalizableId(runId)
  List issues = []
  run.getAllActions().findAll { it.getClass().name == 'io.jenkins.plugins.analysis.core.model.ResultAction' }.each { a ->
    a.result.issues.each { i ->
      issues.add([file: i.fileName, line: i.lineStart, message: i.message, tool: a.id])
    }
  }
  return issues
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

/** The PR's current test merge commit. */
@NonCPS
String mergeCommit(Run build, int prId) {
  return withRepo(build) { GHRepository repo -> repo.getPullRequest(prId).getMergeCommitSha() }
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

/** BuildMulti-PR's post-build script: the log-format review and the style diff comment. */
@NonCPS
List<String> reviewComments(Run build, int prId) {
  return withRepo(build) { GHRepository repo ->
    List<String> errors = []
    GHPullRequest pr = repo.getPullRequest(prId)
    try {
      checkLogging(pr)
    } catch (Exception ex) {
      errors.add('CheckLogging failed: ' + ex.toString())
    }
    try {
      checkStyle(pr, build)
    } catch (Exception ex) {
      errors.add('CheckStyle failed: ' + ex.toString())
    }
    return errors
  }
}

@NonCPS
void checkLogging(GHPullRequest pullRequest) {
  String commentStr = "Please update to the current log standards using `{}`.\n\nFor more information please see the [libfmt documentation](https://fmt.dev/latest/syntax.html)"
  pullRequest.listReviewComments().toList()
      .findAll { BOT_LOGINS.contains(it.getUser().getLogin()) && it.getBody() == commentStr }
      .each { it.delete() }

  pullRequest.listReviews().toList().findAll { BOT_LOGINS.contains(it.getUser().getLogin()) }.each { review ->
    // BuildMulti-PR dismisses first, which GitHub refuses (422) for its own leftover pending review
    if (review.getState() == GHPullRequestReviewState.PENDING) {
      review.delete()
    } else if (review.getBody().isEmpty() && review.getState() in
        [GHPullRequestReviewState.APPROVED, GHPullRequestReviewState.CHANGES_REQUESTED]) {
      review.dismiss('')
    }
  }

  Pattern printfConversion = Pattern.compile('"[^"]*%[-+#0]*(?:\\d+|\\*)?(?:\\.(?:\\d+|\\*))?(?:hh|h|ll|l|z|j|t|L)?[diouxXeEfgGcsp]')
  GHPullRequestReviewBuilder b = pullRequest.createReview()
  for (file in pullRequest.listFiles()) {
    String patch = file.getPatch()
    if (patch == null) {
      continue
    }
    boolean inLogCall = false
    patch.split('\n').eachWithIndex { line, position ->
      if (line.startsWith('-')) {
        return
      }
      if (line.contains('CLog::Log')) {
        inLogCall = true
      }
      if (inLogCall && line.startsWith('+') && printfConversion.matcher(line).find()) {
        b.comment(commentStr, file.getFilename(), position)
      }
      if (line.contains(';') || line.startsWith('@@')) {
        inLogCall = false
      }
    }
  }
  def review = b.create()
  if (review.listReviewComments().toList().size() > 0) {
    review.submit('', GHPullRequestReviewEvent.COMMENT)
  } else {
    review.delete()
  }
}

@NonCPS
void checkStyle(GHPullRequest pullRequest, Run build) {
  String commentStr = "I've made some formatting changes to meet the current code style. The diffs are available in the following links:"
  pullRequest.listComments().toList()
      .findAll { BOT_LOGINS.contains(it.getUser().getLogin()) && it.getBody().startsWith(commentStr) }
      .each { it.delete() }

  def artifacts = build.getArtifacts()
  String url = build.getAbsoluteUrl() + 'artifact/'
  for (artifact in artifacts) {
    String displayName = artifact.getDisplayPath()
    commentStr = commentStr + "\n - [${displayName}](${url + displayName})"
  }
  if (artifacts.size() > 0) {
    commentStr = commentStr + "\n\nFor more information please see our [current code style guidelines](https://github.com/xbmc/xbmc/blob/master/docs/CODE_GUIDELINES.md)."
    pullRequest.comment(commentStr)
  }
}
