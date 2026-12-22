import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest
import com.lesfurets.jenkins.unit.declarative.ParametersDeclaration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ConflictCheckerTest extends DeclarativePipelineTest {
    def script
    Map params = [:]
    List checkouts = []
    List triggered = []
    List messages = []
    // What was changed on GitHub, in order
    List changes = []
    List forks = ['someone/xbmc']
    List rejected = []
    List prs = []
    // The answers GitHub gives about each pull request, the last one for good
    Map<Integer, List> answers = [:]
    Map<Integer, Integer> asked = [:]
    int waits = 0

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
        helper.registerAllowedMethod('githubPush', []) { triggered << 'githubPush' }
        helper.registerAllowedMethod('checkout', [Map]) { Map m -> checkouts << m }
        helper.registerAllowedMethod('echo', [String]) { String m -> messages << m }
        helper.registerAllowedMethod('sleep', [Map]) { Map m -> if (m.time == 4) { waits++ } }
        helper.registerAllowedMethod('string', [Map]) { Map m -> m }
        helper.registerAllowedMethod('withCredentials', [List, Closure]) { List bindings, Closure body ->
            assert bindings[0].credentialsId == '13e4b3a0-8fff-4dc6-b283-677ebd4604e3'
            binding.getVariable('env')[bindings[0].variable] = 'token'
            body()
        }

        script = loadScript('vars/conflictChecker.groovy')
        script.metaClass.masterSha = { String token -> 'abc123' }
        script.metaClass.forks = { String token -> forks }
        script.metaClass.updateMaster = { String token, String fork, String sha ->
            changes << "update ${fork} ${sha}".toString()
            !(fork in rejected)
        }
        script.metaClass.openPullRequests = { String token -> prs }
        script.metaClass.mergeable = { String token, int number ->
            int n = asked.get(number, 0)
            asked[number] = n + 1
            List said = answers[number]
            said[Math.min(n, said.size() - 1)]
        }
        script.metaClass.addLabel = { String token, int number, String label -> changes << "label ${number} ${label}".toString() }
        script.metaClass.comment = { String token, int number, String text -> changes << "comment ${number} ${text}".toString() }
    }

    @AfterEach
    void restoreDeclarations() {
        GroovySystem.metaClassRegistry.removeMetaClass(ParametersDeclaration)
    }

    void pr(int number, Object mergeable, List labels = []) {
        prs << [number: number, title: "Change ${number}".toString(), author: 'author', labels: labels]
        answers[number] = mergeable instanceof List ? mergeable : [mergeable]
    }

    @Test
    void runsOnAPushToXbmc() {
        script.call()
        assert triggered == ['githubPush']
        assert checkouts.size() == 1
        assert checkouts[0].userRemoteConfigs*.url == ['https://github.com/xbmc/xbmc.git']
        assert checkouts[0].branches*.name == ['*/master']
    }

    @Test
    void updatesEveryForkAndCarriesOnPastOneThatRefuses() {
        forks = ['one/xbmc', 'two/xbmc']
        rejected = ['one/xbmc']
        script.call()
        assert changes == ['update one/xbmc abc123', 'update two/xbmc abc123']
        assert 'Could not update one/xbmc' in messages
    }

    @Test
    void labelsAndCommentsOnAPullRequestThatDoesNotMerge() {
        forks = []
        pr(1, false)
        pr(2, true)
        script.call()
        assert changes == ['label 1 Rebase needed', 'comment 1 @author this needs a rebase']
    }

    @Test
    void asksNothingAboutAPullRequestAlreadyLabelled() {
        forks = []
        pr(1, false, ['Type: Fix', 'Rebase needed'])
        script.call()
        assert asked.isEmpty()
        assert changes.isEmpty()
    }

    @Test
    void asksAgainUntilGitHubKnows() {
        forks = []
        pr(1, [null, null, false])
        script.call()
        assert asked[1] == 3
        assert waits == 2
        assert changes[0] == 'label 1 Rebase needed'
    }

    @Test
    void leavesAPullRequestGitHubNeverAnswersFor() {
        forks = []
        pr(1, null)
        pr(2, false)
        script.call()
        assert asked[1] == 16
        assert changes == ['label 2 Rebase needed', 'comment 2 @author this needs a rebase']
    }

    @Test
    void changesNothingOnADryRun() {
        params.DRY_RUN = 'true'
        pr(1, false)
        script.call()
        assert changes.isEmpty()
        assert 'Would update someone/xbmc to abc123' in messages
        assert 'Would label PR#1 and comment: @author this needs a rebase' in messages
    }
}
