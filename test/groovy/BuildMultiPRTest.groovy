import com.lesfurets.jenkins.unit.BasePipelineTest
import hudson.model.BooleanParameterDefinition
import hudson.model.BooleanParameterValue
import hudson.model.ChoiceParameterDefinition
import hudson.model.Result
import hudson.model.StringParameterDefinition
import hudson.model.StringParameterValue
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertThrows

class BuildMultiPRTest extends BasePipelineTest {
    static final String MERGE_SHA = 'abcdef1234567890'
    static final String DIFF = '''diff --git a/xbmc/Application.cpp b/xbmc/Application.cpp
--- a/xbmc/Application.cpp
+++ b/xbmc/Application.cpp
@@ -10,0 +11,3 @@ void CApplication::Foo()
+  int unused = 0;
+  int other = 1;
+  Bar();
@@ -40 +43 @@ void CApplication::Baz()
-  old();
+  replaced();
diff --git a/xbmc/Gone.cpp b/xbmc/Gone.cpp
--- a/xbmc/Gone.cpp
+++ /dev/null
@@ -1,2 +0,0 @@
-gone
-gone
'''
    static final List MASTER_PLATFORMS = ['android-arm-docker', 'android-arm64-docker', 'android-x86-docker',
        'LINUX-64-GL-docker', 'LINUX-64-GLES-docker', 'LINUX-arm-GLES', 'LINUX-aarch64-GLES-docker', 'IOS-ARM64',
        'TVOS', 'OSX-64', 'OSX-ARM64', 'WIN-64', 'WIN-ARM64', 'WIN-UWP-64', 'webos-docker']

    def script
    def jobs
    Map pr
    List files = ['xbmc/Application.cpp']
    Map preCheckResult = [result: null, log: []]
    // Results each job returns, one per attempt; SUCCESS once a job's list is used up
    Map<String, List<String>> results = [:]
    boolean knownFailure = false
    List rulesSeen
    // Jobs whose checkout can't find the pinned merge commit
    List lostPins = []
    // Warnings-plugin issues per job
    Map<String, List<Map>> issues = [:]
    // Warnings published per check
    Map<String, List> published = [:]
    List scheduled = []
    // Every check update: [name, status, conclusion, title]
    List checks = []
    List slack = []
    List stopped = []
    int reviews = 0

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([CHANGE_ID: '123', BUILD_NUMBER: '7', BUILD_URL: 'https://jenkins/pr/7/',
            JOB_NAME: 'BuildMulti-PR-pipeline/PR-123', WORKSPACE: '/ws'])
        binding.getVariable('currentBuild').putAll([durationString: '1 min 2 sec and counting', previousBuild: null])

        helper.registerAllowedMethod('properties', [List], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [Map], null)
        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('logRotator', [Map], null)
        helper.registerAllowedMethod('throttle', [List, Closure]) { List c, Closure body -> body() }
        helper.registerAllowedMethod('ws', [String, Closure]) { String d, Closure body -> body() }
        helper.registerAllowedMethod('sleep', [Integer], null)
        helper.registerAllowedMethod('sh', [Map]) { Map m ->
            !m.returnStdout ? 0 : m.script.startsWith('git diff') ? DIFF : MERGE_SHA + '\n'
        }
        helper.registerAllowedMethod('waitUntil', [Map, Closure]) { Map m, Closure c -> while (!c()) {} }
        helper.registerAllowedMethod('slackSend', [Map]) { Map m -> slack << m }
        helper.registerAllowedMethod('libraryResource', [String]) { String path -> new File("resources/${path}").text }

        jobs = loadScript('vars/platformJobs.groovy')
        binding.setVariable('platformJobs', jobs)
        script = loadScript('vars/buildMultiPR.groovy')
        pr = [head: 'headsha', author: 'Lukas Rusak', authorEmail: 'lukas@example.com', title: 'Fix the thing',
              body: '', base: 'master', source: 'fix-thing', login: 'lrusak',
              url: 'https://github.com/xbmc/xbmc/pull/123', labels: [], closed: false, merged: false]

        Map items = [:]
        script.metaClass.pullRequest = { b, int id -> pr }
        script.metaClass.withRepo = { b, Closure c -> files }
        script.metaClass.mergeableUnknown = { b, int id -> false }
        script.metaClass.preCheck = { b, int id -> preCheckResult }
        script.metaClass.publishCheck = { b, Long id, String name, String sha, String status, String conclusion,
            String title, String url, String summary, List warnings ->
            assert sha == 'headsha'
            checks << [name, status, conclusion, title]
            published[name] = warnings
            return id ?: checks.size() as Long
        }
        script.metaClass.issuesOf = { String runId -> issues[runId.split('#')[0]] ?: [] }
        jobs.metaClass.schedule = { String job, Map params, String pin, upstream ->
            long id = scheduled.size() + 1
            scheduled << [job: job, params: params, pin: pin]
            items[id] = job
            return id
        }
        jobs.metaClass.queueState = { Long id -> [state: 'STARTED', id: "${items[id]}#${id}".toString(), name: items[id]] }
        jobs.metaClass.runState = { String runId ->
            String job = runId.split('#')[0]
            List queue = results[job] ?: []
            [building: false, result: queue ? queue.remove(0) : 'SUCCESS', name: job]
        }
        jobs.metaClass.isKnownFailure = { String runId, List rules -> rulesSeen = rules; knownFailure }
        jobs.metaClass.stop = { Long itemId, String runId -> stopped << runId }
        jobs.metaClass.lostPin = { String runId, String pin -> lostPins.contains(runId.split('#')[0]) }
        script.metaClass.mergeCommit = { b, int id -> 'fedcba9876543210' }
        script.metaClass.reviewComments = { b, int id -> reviews++; [] }
    }

    String result() {
        binding.getVariable('currentBuild').result
    }

    List scheduledJobs() {
        scheduled*.job
    }

    /** The last update of each check. */
    Map lastChecks() {
        checks.collectEntries { [(it[0]): it.drop(1)] }
    }

    Map paramsOf(String job, Map match = [:]) {
        scheduled.find { it.job == job && match.every { k, v -> it.params[k] == v } }
    }

    // Skip rules

    @Test
    void skipsOtherAuthorsWithoutAStatus() {
        script.call(authors: ['Someone Else'])
        assert result() == 'NOT_BUILT'
        assert checks.isEmpty()
        assert scheduled.isEmpty()
    }

    @Test
    void buildsEveryAuthorWithoutAnAuthorList() {
        script.call()
        assert !scheduled.isEmpty()
    }

    @Test
    void matchesAuthorsIgnoringCase() {
        script.call(authors: ['lukas rusak'])
        assert !scheduled.isEmpty()
    }

    @Test
    void skipsClosedAndMergedPRs() {
        pr.closed = true
        assert script.skipReason(null, 123, pr, []) == 'PR #123 is closed, nothing to build'
        pr.merged = true
        assert script.skipReason(null, 123, pr, []) == 'PR #123 is merged, nothing to build'
    }

    @Test
    void skipsOldReleaseBranches() {
        pr.base = 'Omega'
        assert script.skipReason(null, 123, pr, []) == 'Target Omega is not built'
        pr.base = 'Piers'
        assert script.skipReason(null, 123, pr, []) == null
    }

    @Test
    void skipsLabels() {
        pr.labels = ['Type: Fix', 'Jenkins: Ignore']
        assert script.skipReason(null, 123, pr, []) == 'Labelled Jenkins: Ignore'
    }

    @Test
    void skipsTheSkipPhraseInTitleOrBody() {
        pr.body = 'Docs only.\n\n[skip ci]'
        assert script.skipReason(null, 123, pr, []) == 'Skip phrase'
        pr.body = ''
        pr.title = '[Skip CI] typo'
        assert script.skipReason(null, 123, pr, []) == 'Skip phrase'
    }

    @Test
    void skipsWhenOnlyExcludedPathsChange() {
        files = ['docs/README.Linux.md', 'addons/skin.estuary/xml/Home.xml', '.github/workflows/x.yml']
        assert script.skipReason(null, 123, pr, []) == 'Only excluded paths changed'
        files << 'xbmc/Application.cpp'
        assert script.skipReason(null, 123, pr, []) == null
    }

    @Test
    void skipsWhenOnlyDoxFilesChange() {
        files = ['xbmc/addons/kodi-dev-kit/doxygen/General/General.dox', 'xbmc/addons/gui/skin/SkinTimers.dox']
        assert script.skipReason(null, 123, pr, []) == 'Only excluded paths changed'
    }

    // Platform jobs

    @Test
    void startsBuildMultiPRsPlatformsOnMaster() {
        script.call()
        List names = MASTER_PLATFORMS.collect { name -> jobs.forMode('pr').find { it.name == name }.job }
        assert scheduledJobs() == names
    }

    @Test
    void startsWin32InsteadOfWinArm64OnReleaseBranches() {
        pr.base = 'Piers'
        script.call()
        assert scheduledJobs().contains('WIN-32')
        assert !scheduledJobs().contains('WIN-ARM64')
    }

    @Test
    void passesThePRAndPinsTheMergeCommit() {
        script.call()
        Map gl = paramsOf('linux-docker', [RENDERSYSTEM: 'gl'])
        assert gl.pin == MERGE_SHA
        assert gl.params.subMap(['Revision', 'GITHUB_REPO', 'UPLOAD_RESULT', 'BUILD_BINARY_ADDONS', 'PLATFORM',
            'RUN_TESTS', 'FILTER_TESTS', 'ghprbPullId', 'ghprbTargetBranch', 'ghprbActualCommit', 'sha1']) == [
            Revision: 'PR123', GITHUB_REPO: 'xbmc', UPLOAD_RESULT: 'false', BUILD_BINARY_ADDONS: 'false',
            PLATFORM: 'Linux_x86_64', RUN_TESTS: 'true', FILTER_TESTS: '-TestNetwork.PingHost',
            ghprbPullId: '123', ghprbTargetBranch: 'master', ghprbActualCommit: 'headsha',
            sha1: 'origin/pr/123/merge']
        assert paramsOf('LINUX').params.RENDER_SYSTEM == 'gles'
        assert !paramsOf('LINUX').params.containsKey('RENDERSYSTEM')
        assert paramsOf('linux-docker', [PLATFORM: 'Linux_arm64']).params.RENDERSYSTEM == 'gles'
    }

    @Test
    void startsAndroidX86WithOnlyTheGhprbParameters() {
        script.call()
        Map x86 = paramsOf('android-x86-docker')
        assert x86.pin == null
        assert x86.params.ghprbPullId == '123'
        assert x86.params.BUILD_BINARY_ADDONS == 'false'
        assert !x86.params.containsKey('Revision')
        assert !x86.params.containsKey('GITHUB_REPO')
    }

    @Test
    void passesWebosThePRAsGhprbPullId() {
        script.call()
        Map webos = paramsOf('webos-docker')
        assert webos.pin == MERGE_SHA
        assert !webos.params.containsKey('Revision')
        assert webos.params.ghprbPullId == '123'
        assert webos.params.qualityGateThreshold == '2'
    }

    // Results, status and Slack

    @Test
    void reportsSuccess() {
        script.call()
        assert result() != 'FAILURE'
        assert binding.getVariable('currentBuild').displayName == 'pr123-abcdef1-7'
        assert lastChecks().keySet() == (MASTER_PLATFORMS + 'BuildMulti-PR') as Set
        assert lastChecks()['BuildMulti-PR'] == ['COMPLETED', 'SUCCESS', '15 success']
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'SUCCESS', 'WIN-64: SUCCESS']
        assert reviews == 1
        assert slack.size() == 1
        assert slack[0].color == 'good'
        assert slack[0].message == 'BuildMulti-PR-pipeline/PR-123 - pr123-abcdef1-7 Success after 1 min 2 sec ' +
            '(<https://jenkins/pr/7/|Open>)\nFix the thing'
    }

    @Test
    void reportsUnstableAsAFailedStatus() {
        results['WIN-64'] = ['UNSTABLE']
        script.call()
        assert result() == 'UNSTABLE'
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'FAILURE', 'WIN-64: UNSTABLE']
        assert lastChecks()['BuildMulti-PR'] == ['COMPLETED', 'FAILURE', '14 success, 1 unstable']
        assert slack[0].color == 'warning'
        assert slack[0].message.contains(' Unstable after ')
    }

    @Test
    void reportsFailure() {
        results['OSX-64'] = ['FAILURE']
        script.call()
        assert result() == 'FAILURE'
        assert lastChecks()['OSX-64'] == ['COMPLETED', 'FAILURE', 'OSX-64: FAILURE']
        assert lastChecks()['BuildMulti-PR'][1] == 'FAILURE'
        assert slack[0].color == 'danger'
        assert slack[0].message.contains(' Failure after ')
    }

    @Test
    void reportsRepeatedFailure() {
        binding.getVariable('currentBuild').previousBuild = [result: 'FAILURE']
        results['OSX-64'] = ['FAILURE']
        script.call()
        assert slack[0].message.contains(' Still Failing after ')
    }

    @Test
    void reportsBackToNormal() {
        binding.getVariable('currentBuild').previousBuild = [result: 'UNSTABLE']
        script.call()
        assert slack[0].message.contains(' Back to normal after ')
    }

    @Test
    void failsWhenAJobIsAborted() {
        results['TVOS'] = ['ABORTED']
        script.call()
        assert result() == 'FAILURE'
        assert lastChecks()['TVOS'] == ['COMPLETED', 'CANCELLED', 'TVOS: ABORTED']
    }

    // Pre-checks

    @Test
    void abortsOnMergeConflictsWithoutBuilding() {
        preCheckResult = [result: 'ABORTED', log: ['ERROR: This PR has merge conflicts']]
        script.call()
        assert result() == 'ABORTED'
        assert scheduled.isEmpty()
        assert reviews == 1
        assert lastChecks()['BuildMulti-PR'] == ['COMPLETED', 'FAILURE', 'ERROR: This PR has merge conflicts']
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'CANCELLED', 'ERROR: This PR has merge conflicts']
        assert slack.isEmpty()
    }

    @Test
    void waitsForGitHubToWorkOutMergeability() {
        int unknown = 3
        int sleeps = 0
        script.metaClass.mergeableUnknown = { b, int id -> unknown-- > 0 }
        script.metaClass.sleep = { long s -> sleeps++ }
        script.call()
        assert sleeps == 3
        assert !scheduled.isEmpty()
    }

    @Test
    void stopsWaitingForMergeabilityAfterTwoMinutes() {
        int sleeps = 0
        script.metaClass.mergeableUnknown = { b, int id -> true }
        script.metaClass.sleep = { long s -> sleeps++ }
        script.call()
        assert sleeps == 12
    }

    @Test
    void tellsUnknownMergeabilityFromConflicts() {
        assert script.mergeError(true) == null
        assert script.mergeError(false) == 'ERROR: This PR has merge conflicts'
        assert script.mergeError(null) ==
            'ERROR: GitHub has not worked out whether this PR merges cleanly yet, try again later'
    }

    @Test
    void stopsOnAPRClosedAfterTheTrigger() {
        preCheckResult = [result: 'NOT_BUILT', log: ['PR #123 is closed, nothing to build']]
        script.call()
        assert result() == 'NOT_BUILT'
        assert scheduled.isEmpty()
        assert reviews == 0
        assert slack.isEmpty()
        assert lastChecks().values().every { it[0..1] == ['COMPLETED', 'CANCELLED'] }
    }

    // Retries

    @Test
    void retriesAKnownFailureOnce() {
        knownFailure = true
        results['WIN-64'] = ['FAILURE', 'FAILURE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64') == 2
        assert result() == 'FAILURE'
    }

    @Test
    void retriesAKnownFailureTwiceOnApple() {
        knownFailure = true
        results['IOS-ARM64'] = ['FAILURE', 'UNSTABLE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('IOS-ARM64') == 3
        assert result() == 'SUCCESS' || result() == null
    }

    @Test
    void checksFailuresAgainstTheLibrarysRules() {
        knownFailure = true
        results['WIN-64'] = ['FAILURE']
        script.call()
        assert rulesSeen.size() == 14
    }

    @Test
    void retryRulesMatchKnownFailures() {
        List rules = jobs.retryRules(new File('resources/failures.txt').text)
        [
            'java.nio.channels.ClosedChannelException',
            'foo.obj : fatal error C1090: PDB API call failed, error code \'23\'',
            'FAILURE: Gradle build daemon disappeared unexpectedly (it may have been killed or may have crashed)',
            '[  FAILED  ] TestJobManager.CancelJob (5003 ms)',
            '/bin/sh: line 1: 1234 Segmentation fault      (core dumped) build/kodi-test',
            'hdiutil: detach: drive not detached',
            'Agent went offline during the build',
        ].each { line ->
            assert jobs.matchesAny(new BufferedReader(new StringReader("before\n${line}\nafter")), rules), line
        }
    }

    @Test
    void retryRulesIgnoreOrdinaryFailures() {
        List rules = jobs.retryRules(new File('resources/failures.txt').text)
        String log = '''xbmc/Application.cpp:42:5: error: use of undeclared identifier 'foo'
[  FAILED  ] TestFileItem.GetPath (1 ms)
make: *** [Makefile:123: all] Error 2
ERROR: script returned exit code 2'''
        assert !jobs.matchesAny(new BufferedReader(new StringReader(log)), rules)
    }

    @Test
    void retryRulesSkipBlankLines() {
        assert jobs.retryRules('a\n\nb\n') == ['a', 'b']
        assert !jobs.matchesAny(new BufferedReader(new StringReader('anything')), jobs.retryRules('\n'))
    }

    @Test
    void retriesOnTheNewMergeCommitWhenThePinIsGone() {
        lostPins << 'WIN-64'
        results['WIN-64'] = ['FAILURE', 'SUCCESS']
        script.call()
        assert scheduled.findAll { it.job == 'WIN-64' }*.pin == [MERGE_SHA, 'fedcba9876543210']
        assert result() == 'SUCCESS'
    }

    @Test
    void showsARetryInTheCheck() {
        knownFailure = true
        results['WIN-64'] = ['FAILURE', 'SUCCESS']
        script.call()
        List win = checks.findAll { it[0] == 'WIN-64' }
        assert win*.get(1) == ['QUEUED', 'IN_PROGRESS', 'IN_PROGRESS', 'IN_PROGRESS', 'COMPLETED']
        assert win[2][3] == 'WIN-64: FAILURE, retrying'
    }

    @Test
    void keepsBuildingWhenGitHubRefusesACheck() {
        script.metaClass.publishCheck = { b, Long id, String name, String sha, String status, String conclusion,
            String title, String url, String summary, List warnings -> throw new IOException('rate limited') }
        script.call()
        assert scheduledJobs().size() == MASTER_PLATFORMS.size()
        assert slack[0].color == 'good'
    }

    @Test
    void retriesALostPinOnlyWithinTheRetries() {
        lostPins << 'WIN-64'
        results['WIN-64'] = ['FAILURE', 'FAILURE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64') == 2
        assert result() == 'FAILURE'
    }

    @Test
    void doesNotRetryALostPinOnAnUnpinnedJob() {
        lostPins << 'android-x86-docker'
        results['android-x86-docker'] = ['FAILURE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('android-x86-docker') == 1
    }

    @Test
    void recognisesTheCheckoutFailure() {
        String log = '''Checking out Revision abcdef1234567890 (detached)
ERROR: Could not checkout abcdef1234567890
hudson.plugins.git.GitException: Command "git rev-parse abcdef1234567890^{commit}" returned status code 128:'''
        assert jobs.matchesAny(new BufferedReader(new StringReader(log)), [jobs.checkoutFailure(MERGE_SHA)])
        assert !jobs.matchesAny(new BufferedReader(new StringReader(log)), [jobs.checkoutFailure('0123456789abcdef')])
    }

    @Test
    void doesNotRetryAnUnknownFailure() {
        results['WIN-64'] = ['FAILURE', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64') == 1
        assert result() == 'FAILURE'
    }

    @Test
    void doesNotRetryAnAbortedJob() {
        knownFailure = true
        results['WIN-64'] = ['ABORTED', 'SUCCESS']
        script.call()
        assert scheduledJobs().count('WIN-64') == 1
    }

    // Errors and aborts

    @Test
    void setsAFailedStatusWhenTheBuildErrors() {
        script.metaClass.preCheck = { b, int id -> throw new IllegalStateException('GitHub is down') }
        assertThrows(IllegalStateException) { script.call() }
        assert lastChecks()['BuildMulti-PR'] == ['COMPLETED', 'FAILURE', 'Build error: GitHub is down']
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'CANCELLED', 'Cancelled']
        assert slack.isEmpty()
    }

    @Test
    void stopsTheRunningJobWhenAborted() {
        jobs.metaClass.runState = { String runId ->
            if (runId.startsWith('WIN-64#')) {
                throw new FlowInterruptedException(Result.ABORTED)
            }
            [building: false, result: 'SUCCESS', name: runId]
        }
        // JenkinsPipelineUnit's parallel rethrows a branch's exception as a RuntimeException
        assertThrows(Exception) { script.call() }
        assert stopped.any { it.startsWith('WIN-64#') }
        // Every check completes; the summary can't be checked for CANCELLED, as the abort arrives rewrapped
        assert lastChecks().values().every { it[0] == 'COMPLETED' }
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'CANCELLED', 'Cancelled']
        assert reviews == 0
    }

    // New warnings

    @Test
    void readsTheLinesAPRChanged() {
        assert script.changedLines(DIFF) == ['xbmc/Application.cpp': [[11, 13], [43, 43]]]
    }

    @Test
    void readsContentThatLooksLikeAHeaderAsContent() {
        String diff = '''diff --git a/xbmc/A.cpp b/xbmc/A.cpp
--- a/xbmc/A.cpp
+++ b/xbmc/A.cpp
@@ -5 +5,2 @@
--- removed;
+++ counter;
+-- other;
@@ -20,0 +22 @@
+  last();
\\ No newline at end of file
'''
        assert script.changedLines(diff) == ['xbmc/A.cpp': [[5, 6], [22, 22]]]
    }

    @Test
    void keepsOnlyWarningsOnChangedLines() {
        List found = script.newWarnings([
            [file: '/home/jenkins/ws/xbmc/Application.cpp', line: 12, message: 'unused variable'],
            [file: 'C:\\ws\\xbmc\\Application.cpp', line: 43, message: 'conversion'],
            [file: '/ws/xbmc/Application.cpp', line: 12, message: 'unused variable'],
            [file: '/ws/xbmc/Application.cpp', line: 20, message: 'not ours'],
            [file: '/ws/xbmc/Other.cpp', line: 12, message: 'not ours either'],
        ], script.changedLines(DIFF))
        assert found == [[path: 'xbmc/Application.cpp', line: 12, message: 'unused variable'],
                         [path: 'xbmc/Application.cpp', line: 43, message: 'conversion']]
    }

    @Test
    void namesNewWarningsInThePlatformsCheck() {
        issues['WIN-64'] = [[file: 'C:\\ws\\xbmc\\Application.cpp', line: 11, message: 'C4189']]
        script.call()
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'SUCCESS', 'WIN-64: SUCCESS, 1 new warning']
        assert published['WIN-64'] == [[path: 'xbmc/Application.cpp', line: 11, message: 'C4189']]
        assert published['OSX-64'] == []
    }

    @Test
    void summarisesAtMostAHundredWarnings() {
        List warnings = (1..101).collect { [path: 'a.cpp', line: it, message: 'w'] }
        String summary = script.warningsSummary(warnings)
        assert summary.startsWith('Warnings on lines this PR changed:\n\n- `a.cpp:1` w\n')
        assert summary.endsWith('\n- and 1 more')
        assert script.warningsSummary([]) == null
    }

    @Test
    void finishesTheCheckWhenGitHubRejectsTheAnnotations() {
        issues['WIN-64'] = [[file: 'xbmc/Application.cpp', line: 11, message: 'C4189']]
        script.metaClass.publishCheck = { b, Long id, String name, String sha, String status, String conclusion,
            String title, String url, String summary, List warnings ->
            if (warnings) {
                throw new IOException('422 annotation path invalid')
            }
            checks << [name, status, conclusion, title]
            return id ?: checks.size() as Long
        }
        script.call()
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'SUCCESS', 'WIN-64: SUCCESS, 1 new warning']
    }

    @Test
    void finishesTheCheckWhenTheWarningsCantBeRead() {
        script.metaClass.issuesOf = { String runId -> throw new IllegalStateException('no warnings plugin') }
        script.call()
        assert lastChecks()['WIN-64'] == ['COMPLETED', 'SUCCESS', 'WIN-64: SUCCESS']
    }

    // Parameter values

    @Test
    void createsValuesByTheJobsDefinitions() {
        List definitions = [
            new BooleanParameterDefinition('UPLOAD_RESULT', true, ''),
            new BooleanParameterDefinition('RUN_TESTS', false, ''),
            new StringParameterDefinition('Revision', 'master', ''),
            new StringParameterDefinition('GITHUB_REPO', 'xbmc', ''),
        ]
        Map values = jobs.parameterValues(definitions, [UPLOAD_RESULT: 'false', Revision: 'PR123',
            ghprbPullId: '123']).collectEntries { [(it.name): it] }
        assert values.UPLOAD_RESULT instanceof BooleanParameterValue
        assert values.UPLOAD_RESULT.value == false
        assert values.RUN_TESTS.value == false
        assert values.Revision.value == 'PR123'
        assert values.GITHUB_REPO.value == 'xbmc'
        assert values.ghprbPullId instanceof StringParameterValue
        assert values.ghprbPullId.value == '123'
    }

    @Test
    void passesAValueAChoiceDoesNotListAsAString() {
        List definitions = [new ChoiceParameterDefinition('Configuration', ['Release', 'Debug'] as String[], '')]
        Map values = jobs.parameterValues(definitions, [Configuration: 'Default']).collectEntries { [(it.name): it] }
        assert values.Configuration instanceof StringParameterValue
        assert values.Configuration.value == 'Default'
    }
}
