import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PlatformCommonTest extends BasePipelineTest {
    def script
    List<Map> checkouts = []
    int retries

    @BeforeEach
    void setUp() {
        super.setUp()
        binding.getVariable('env').putAll([BUILD_NUMBER: '7'])
        helper.registerAllowedMethod('retry', [Integer, Closure]) { Integer n, Closure body -> retries = n; body() }
        helper.registerAllowedMethod('checkout', [Map]) { Map scm -> checkouts << scm; [GIT_COMMIT: '0123456789abcdef'] }
        script = loadScript('vars/platformCommon.groovy')
    }

    @Test
    void suffixesTheReleaseBranchesOfXbmcWithTheSeparator() {
        assert script.workspaceSuffix('xbmc', 'Piers', null, null, '_') == '_Piers'
        assert script.workspaceSuffix('xbmc', 'Omega', null, null, '-') == '-Omega'
        assert script.workspaceSuffix('xbmc', 'master', null, null, '_') == ''
        assert script.workspaceSuffix('lrusak', 'Piers', null, null, '_') == ''
    }

    @Test
    void suffixesAPullRequestToAReleaseBranch() {
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'Nexus', '_') == '_Nexus'
        assert script.workspaceSuffix('xbmc', 'PR1', 'xbmc/xbmc', 'master', '_') == ''
        assert script.workspaceSuffix('xbmc', 'PR1', 'lrusak/xbmc', 'Nexus', '_') == ''
    }

    @Test
    void checksOutAndNamesTheBuild() {
        Map scm = script.checkoutRevision(repo: 'lrusak', revision: 'my-branch', reference: '', timeout: 60)
        assert scm.GIT_COMMIT == '0123456789abcdef'
        assert retries == 5
        Map c = checkouts[0]
        assert c.branches == [[name: 'my-branch']]
        assert c.userRemoteConfigs[0].url == 'https://github.com/lrusak/xbmc.git'
        assert c.userRemoteConfigs[0].refspec == '+refs/heads/*:refs/remotes/origin/* +refs/heads/*:refs/remotes/lrusak/*'
        assert c.extensions[0].subMap(['reference', 'timeout', 'honorRefspec']) == [reference: '', timeout: 60, honorRefspec: true]
        assert binding.getVariable('currentBuild').displayName == 'lrusak-my-branch-0123456-#7'
    }

    @Test
    void fetchesThePullRequestRefsAndHonorsTheRefspecUnlessTold() {
        script.checkoutRevision(repo: 'xbmc', revision: 'PR123', pullId: '123', reference: '/ws/../kodi', timeout: 40)
        assert checkouts[0].userRemoteConfigs[0].refspec.contains('+refs/pull/123/*:refs/remotes/origin/pr/123/*')
        assert checkouts[0].extensions[0].reference == '/ws/../kodi'
        script.checkoutRevision(repo: 'xbmc', revision: 'master', reference: '', timeout: 40, honorRefspec: false)
        assert checkouts[1].extensions[0].honorRefspec == false
        assert !checkouts[1].userRemoteConfigs[0].refspec.contains('refs/pull')
    }
}
