import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PlatformCommonTest extends BasePipelineTest {
    def script
    List<Map> checkouts = []
    int retries
    List<Map> publishers = []
    List sleeps = []

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([BUILD_NUMBER: '7', WORKSPACE: '/ws'])
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> retries = n; body() }
        helper.registerAllowedMethod('checkout', [Map]) { Map scm -> checkouts << scm; [GIT_COMMIT: '0123456789abcdef'] }
        helper.registerAllowedMethod('sshPublisher', [Map]) { Map m -> publishers << m }
        helper.registerAllowedMethod('sshPublisherDesc', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sshTransfer', [Map]) { Map m -> m }
        helper.registerAllowedMethod('sleep', [Map]) { Map m -> sleeps << "${m.time} ${m.unit}".toString() }
        script = loadScript('vars/platformCommon.groovy')
    }

    @Test
    void suffixesTheReleaseBranchesOfXbmc() {
        assert script.workspaceSuffix('xbmc', 'Piers', null, null) == '_Piers'
        assert script.workspaceSuffix('xbmc', 'master', null, null) == ''
        assert script.workspaceSuffix('lrusak', 'Piers', null, null) == ''
    }

    @Test
    void suffixesAPullRequestToAReleaseBranch() {
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'Nexus') == '_Nexus'
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'master') == ''
        assert script.workspaceSuffix('xbmc', 'PR1', 'lrusak/xbmc', 'Nexus') == ''
    }

    @Test
    void checksOutAndNamesTheBuild() {
        Map scm = script.checkoutRevision('lrusak', 'my-branch', null)
        assert scm.GIT_COMMIT == '0123456789abcdef'
        assert retries == 5
        Map c = checkouts[0]
        assert c.branches == [[name: 'my-branch']]
        assert c.userRemoteConfigs[0].url == 'https://github.com/lrusak/xbmc.git'
        assert c.userRemoteConfigs[0].refspec == '+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/lrusak/*'
        assert c.extensions[0].subMap(['reference', 'timeout', 'honorRefspec']) ==
            [reference: '/ws/../kodi', timeout: 60, honorRefspec: true]
        assert binding.getVariable('currentBuild').displayName == 'lrusak-my-branch-0123456-#7'
    }

    @Test
    void fetchesThePullRequestRefsOnlyForAPullRequest() {
        script.checkoutRevision('xbmc', 'PR123', '123')
        assert checkouts[0].userRemoteConfigs[0].refspec.contains('+refs/pull/123/*:refs/remotes/origin/pr/123/*')
        script.checkoutRevision('xbmc', 'master', null)
        assert !checkouts[1].userRemoteConfigs[0].refspec.contains('refs/pull')
    }

    @Test
    void uploadsToTheMirrorsAndMovesTheFiles() {
        script.upload('kodi-1-x86*', 'kodi-1-x86.apk,kodi-1-x86.aab', 'test-builds', 'android/x86')
        assert retries == 3
        assert publishers[0].failOnError
        List<Map> descs = publishers[0].publishers
        assert descs*.configName == ['mirrors-upload', 'jenkins-move-kodi']
        assert descs[0].transfers == [[sourceFiles: 'kodi-1-x86*', flatten: true]]
        assert descs[1].transfers == [[execCommand:
            '/usr/local/bin/jenkins-move-kodi.sh kodi-1-x86.apk,kodi-1-x86.aab test-builds/android/x86']]
        assert sleeps.isEmpty()
    }
}
