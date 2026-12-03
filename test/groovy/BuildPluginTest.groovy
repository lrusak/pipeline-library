import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildPluginTest extends BasePipelineTest {
    static final List ALL_PLATFORMS = ['android-armv7', 'android-aarch64', 'ios-aarch64', 'osx-x86_64', 'osx-arm64',
        'tvos-aarch64', 'windows-arm64', 'windows-i686', 'windows-x86_64']

    // Looked up at run time: compiling against it needs workflow-api's classes
    static final Class THROTTLE_JOB_PROPERTY = Class.forName('hudson.plugins.throttleconcurrents.ThrottleJobProperty')

    def script
    List tasks
    List categories
    List crons
    List slack
    List parameters

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([JOB_NAME: 'binary-addons/audiodecoder.example/Q', BUILD_NUMBER: '3',
            BUILD_URL: 'https://jenkins/addon/3/'])
        binding.setVariable('params', [:])

        tasks = null
        categories = []
        crons = []
        slack = []
        helper.registerAllowedMethod('disableResume', [], null)
        helper.registerAllowedMethod('durabilityHint', [String], null)
        helper.registerAllowedMethod('cron', [String]) { String spec -> crons << spec }
        helper.registerAllowedMethod('pipelineTriggers', [Object], null)
        helper.registerAllowedMethod('parameters', [List]) { List p -> parameters = p }
        helper.registerAllowedMethod('booleanParam', [Map]) { Map m -> m }
        helper.registerAllowedMethod('parallel', [Map]) { Map t -> tasks = t.keySet().findAll { it != 'failFast' } as List }
        helper.registerAllowedMethod('slackSend', [Map]) { Map m -> slack << m }

        def descriptor = [getCategories: { categories }, save: {}]
        THROTTLE_JOB_PROPERTY.metaClass.static.fetchDescriptor = { -> descriptor }

        script = loadScript('vars/buildPlugin.groovy')
    }

    @AfterEach
    void tearDown() {
        GroovySystem.metaClassRegistry.removeMetaClass(THROTTLE_JOB_PROPERTY)
    }

    @Test
    void buildsEveryPlatformForTheDevelopmentVersion() {
        script.call(version: 'Q')
        assert tasks == ALL_PLATFORMS
    }

    @Test
    void buildsOnlyThePlatformsAVersionSupports() {
        script.call(version: 'Piers')
        assert tasks == ALL_PLATFORMS
        script.call(version: 'Nexus')
        assert tasks == ALL_PLATFORMS - 'windows-arm64'
        script.call(version: 'Matrix')
        assert tasks == ALL_PLATFORMS - ['osx-arm64', 'windows-arm64']
    }

    @Test
    void defaultsToTheOldestVersion() {
        script.call()
        assert tasks == ALL_PLATFORMS - ['osx-arm64', 'windows-arm64']
    }

    @Test
    void buildsTheGivenPlatforms() {
        script.call(version: 'Q', platforms: ['android-aarch64', 'osx-arm64'])
        assert tasks == ['android-aarch64', 'osx-arm64']
    }

    @Test
    void buildsEveryPlatformWhenOneIsUnknown() {
        script.call(version: 'Q', platforms: ['android-aarch64', 'amiga-m68k'])
        assert tasks == ALL_PLATFORMS
    }

    @Test
    void addsAThrottleCategoryPerPlatformAndVersion() {
        script.call(version: 'Q', platforms: ['android-aarch64', 'osx-arm64'])
        assert categories*.categoryName == ['binary-addons/android-aarch64-Q', 'binary-addons/osx-arm64-Q']
        script.call(version: 'Q', platforms: ['android-aarch64'])
        assert categories.size() == 2
    }

    @Test
    void runsWeeklyOnlyForTheDevelopmentVersionBranch() {
        binding.getVariable('env').BRANCH_NAME = 'Q'
        script.call(version: 'Q')
        assert crons == ['@weekly']
        crons.clear()
        binding.getVariable('env').BRANCH_NAME = 'Piers'
        script.call(version: 'Piers')
        assert crons.isEmpty()
    }

    @Test
    void offersADeployCheckboxPerDeployablePlatform() {
        script.call(version: 'Q')
        assert parameters*.name == ['deploy-android-armv7', 'deploy-android-aarch64', 'deploy-osx-x86_64',
            'deploy-osx-arm64', 'deploy-windows-arm64', 'deploy-windows-i686', 'deploy-windows-x86_64']
        assert parameters.every { it.defaultValue == true }
    }

    @Test
    void deploysOnlyTickedPlatforms() {
        List deployable = ['android-armv7', 'osx-arm64', 'windows-x86_64']
        assert script.tickedPlatforms(['deploy-android-armv7': true, 'deploy-osx-arm64': false,
            'deploy-windows-x86_64': true], deployable) == ['android-armv7', 'windows-x86_64']
    }

    @Test
    void deploysPlatformsWithoutACheckboxYet() {
        assert script.tickedPlatforms([:], ['android-armv7', 'osx-arm64']) == ['android-armv7', 'osx-arm64']
    }

    @Test
    void deploysTickedPlatformsWithoutADeployParam() {
        assert script.deployFor([:], ['android-armv7', 'osx-arm64'], ['osx-arm64']) == ['osx-arm64']
    }

    @Test
    void deploysTheDeployParamsTickedPlatforms() {
        assert script.deployFor([deploy: ['android-armv7', 'osx-arm64', 'ios-armv7']],
            ['android-armv7', 'osx-arm64', 'ios-armv7'], ['android-armv7', 'windows-x86_64']) == ['android-armv7']
    }

    @Test
    void notifiesSlackPerPlatform() {
        script.slackNotifier('FAILURE', 'osx-arm64')
        script.slackNotifier(null, 'windows-x86_64')
        assert slack == [
            [channel: '#buildserver-addons', color: 'danger',
             message: 'binary-addons/audiodecoder.example/Q #3 for osx-arm64 FAILURE (<https://jenkins/addon/3/|Open>)'],
            [channel: '#buildserver-addons', color: 'danger',
             message: 'binary-addons/audiodecoder.example/Q #3 for windows-x86_64 UNKNOWN (<https://jenkins/addon/3/|Open>)'],
        ]
    }
}
