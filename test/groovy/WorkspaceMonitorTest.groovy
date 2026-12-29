import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import hudson.FilePath
import hudson.slaves.WorkspaceList
import java.util.logging.Level
import java.util.logging.LogRecord
import jenkins.model.Jenkins
import org.jenkinsci.plugins.workflow.flow.FlowExecutionList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class WorkspaceMonitorTest extends DeclarativePipelineTest {
    def script
    Map params = [:]
    List schedules = []
    List slack = []
    List released = []
    List locks = []
    List unknown = []
    List messages = []
    List evidence = []

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.setVariable('params', params)
        ParametersDeclaration.metaClass.booleanParam = { Map m -> }

        helper.registerAllowedMethod('buildDiscarder', [Object], null)
        helper.registerAllowedMethod('disableConcurrentBuilds', [], null)
        helper.registerAllowedMethod('logRotator', [Map], null)
        helper.registerAllowedMethod('skipDefaultCheckout', [], null)
        helper.registerAllowedMethod('timeout', [Map], null)
        helper.registerAllowedMethod('cron', [String]) { String s -> schedules << s }
        helper.registerAllowedMethod('slackSend', [Map]) { Map m -> slack << m.message }
        helper.registerAllowedMethod('unstable', [String]) { binding.getVariable('currentBuild').putAll([result: 'UNSTABLE', currentResult: 'UNSTABLE']) }
        script = loadScript('vars/workspaceMonitor.groovy')
        helper.registerAllowedMethod('echo', [String]) { String m -> messages << m }
        script.metaClass.workspaceLocks = { boolean release, String reported ->
            released << release
            [stale: locks, running: 2, unknown: unknown, evidence: evidence]
        }
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
        GroovySystem.metaClassRegistry.removeMetaClass(Jenkins)
        GroovySystem.metaClassRegistry.removeMetaClass(FlowExecutionList)
        Jenkins.logRecords = []
    }

    @Test
    void runsHourlyAndSaysNothingWithoutStaleLocks() {
        script.call()
        assert schedules == ['H * * * *']
        assert released == [false]
        assert slack.isEmpty()
        assert messages.contains('2 locks held by running or just finished builds, 0 by finished ones, 0 by something else')
        assert binding.getVariable('currentBuild').currentResult == 'SUCCESS'
    }

    @Test
    void onlyListsLocksItCannotIdentify() {
        unknown = ['gotham: /ws/other (Executor #0)']
        script.call()
        assert messages.contains('Not checked: gotham: /ws/other (Executor #0)')
        assert binding.getVariable('currentBuild').currentResult == 'SUCCESS'
    }

    @Test
    void reportsStaleLocks() {
        locks = ['gotham: /ws/webos-docker (webos-docker #1)']
        evidence = ['the report']
        script.call()
        assert binding.getVariable('currentBuild').currentResult == 'UNSTABLE'
        assert slack.size() == 1
        assert slack[0].contains('webos-docker #1')
        assert messages.contains('the report')
        assert binding.getVariable('currentBuild').keepLog == true
    }

    @Test
    void doesNotAnnounceTheSameLocksAgain() {
        locks = ['gotham: /ws/webos-docker (webos-docker #1)']
        binding.getVariable('currentBuild').previousBuild = [description: locks[0]]
        script.call()
        assert slack.isEmpty()
    }

    @Test
    void releasesThemWhenAsked() {
        params.RELEASE = true
        locks = ['gotham: /ws/webos-docker (webos-docker #1)']
        script.call()
        assert released == [true]
        assert slack.isEmpty()
        assert binding.getVariable('currentBuild').currentResult == 'SUCCESS'
    }

    @Test
    void readsTheBuildFromTheThreadHoldingALock() {
        assert script.holderBuild('something context=CpsStepContext[12:node]:webos-docker#20241}') ==
            [job: 'webos-docker', number: 20241]
        assert script.holderBuild('Executor #0 for gotham') == null
    }

    List kept = []

    /** A real lock, taken an hour ago by a thread of the given name. */
    static void lock(WorkspaceList locks, String path, String threadName) {
        Thread t = new Thread({ locks.acquire(new FilePath(new File(path))) } as Runnable, threadName)
        t.start()
        t.join()
        def inUse = WorkspaceList.getDeclaredField('inUse')
        inUse.accessible = true
        def entry = inUse.get(locks).values().find { it.path.remote == path }
        def time = entry.getClass().getField('time')
        time.accessible = true
        time.setLong(entry, System.currentTimeMillis() - 3600 * 1000)
    }

    /** The check itself on a fresh copy of the script, with Jenkins' locks and builds faked. */
    Map check(WorkspaceList locks, Set used, boolean release, String reported = '') {
        def real = loadScript('vars/workspaceMonitor.groovy')
        real.metaClass.workspacesOfRunningBuilds = { -> used }
        def jobs = [running: [isBuilding: { true }], done: [isBuilding: { false }, startTimeInMillis: 0L, duration: 0L, number: 2, result: 'ABORTED',
                           parent: [fullName: 'done'], causes: [[shortDescription: 'a pull request']],
                           keepLog: { boolean keep -> kept << 'done' },
                           getActions: { Class c -> [[causes: [[shortDescription: 'Superseded by #3']]]] },
                           getLog: { int n -> ['Superseded by #3', 'last line'] }]]
        FlowExecutionList.metaClass.static.get = { -> [] }
        Jenkins.metaClass.static.get = { ->
            [computers: [[name: 'gotham', workspaceList: locks]],
             getItemByFullName: { String job -> [getBuildByNumber: { int n -> jobs[job] }] }]
        }
        return real.workspaceLocks(release, reported)
    }

    @Test
    void findsTheLocksNoRunningBuildHolds() {
        WorkspaceList locks = new WorkspaceList()
        lock(locks, '/ws/running', 'Executor : PlaceholderTask{context=CpsStepContext[3:node]:running#1}')
        lock(locks, '/ws/done', 'Executor : PlaceholderTask{context=CpsStepContext[3:node]:done#2}')
        lock(locks, '/ws/used', 'CpsVmExecutorService [#1]')
        lock(locks, '/ws/left', 'CpsVmExecutorService [#2]')
        lock(locks, '/ws/freestyle', 'Executor #0 for gotham')
        lock(locks, '/ws/busy', 'Running CpsFlowExecution[Owner[other/3:other #3]]')
        Map expected = [stale: ['gotham: /ws/busy (ws step, no running build)', 'gotham: /ws/done (done #2)', 'gotham: /ws/left (ws step, no running build)'],
                        running: 2, unknown: ['gotham: /ws/freestyle (Executor #0 for gotham)']]
        Jenkins.logRecords = [new LogRecord(Level.WARNING, 'completing CpsStepContext[3:node]:done#2, likely to hang'),
                              new LogRecord(Level.WARNING, 'completing done#21')]
        Map found = check(locks, ['gotham:/ws/used'] as Set, false)
        assert found.subMap(expected.keySet()) == expected
        assert found.evidence.size() == 3
        String report = found.evidence.find { it.startsWith('=== gotham: /ws/done') }
        assert ['result ABORTED', 'interrupted: Superseded by #3', 'still listed as executing: false', 'last line',
                'likely to hang'].every { report.contains(it) }
        assert !report.contains('done#21')
        assert !report.contains('could not collect')
        assert kept == ['done']

        Map again = check(locks, ['gotham:/ws/used'] as Set, true, expected.stale.join('<br>'))
        assert again.stale == expected.stale
        assert again.evidence == []
        assert check(locks, ['gotham:/ws/used'] as Set, false).stale == []
    }
}
