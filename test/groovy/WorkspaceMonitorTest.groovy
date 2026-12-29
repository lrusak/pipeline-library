import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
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
        script.metaClass.workspaceLocks = { boolean release -> released << release; [stale: locks, running: 2, unknown: unknown] }
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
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
        script.call()
        assert binding.getVariable('currentBuild').currentResult == 'UNSTABLE'
        assert slack.size() == 1
        assert slack[0].contains('webos-docker #1')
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
}
