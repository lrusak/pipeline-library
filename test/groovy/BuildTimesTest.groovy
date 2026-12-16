import com.lesfurets.jenkins.unit.BasePipelineTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class BuildTimesTest extends BasePipelineTest {
    def script

    @BeforeEach
    void setUp() {
        super.setUp()
        script = loadScript('vars/buildTimes.groovy')
    }

    @Test
    void formatsDurations() {
        assert script.duration(900) == '1s'
        assert script.duration(42_000) == '42s'
        assert script.duration(125_000) == '2m 5s'
        assert script.duration(3_780_000) == '1h 3m'
        assert script.duration(0) == '0s'
    }

    @Test
    void tellsTheWaitFromTheBuild() {
        long start = System.currentTimeMillis() - 600_000
        binding.getVariable('currentBuild').startTimeInMillis = start
        binding.getVariable('env').WORK_STARTED = (start + 120_000).toString()
        Map t = script.times()
        assert t.began
        assert t.waited == 120_000
        assert t.built >= 480_000 && t.built < 490_000
    }

    @Test
    void countsTheWholeRunAsWaitingBeforeTheWorkStarts() {
        binding.getVariable('currentBuild').startTimeInMillis = System.currentTimeMillis() - 300_000
        Map t = script.times()
        assert !t.began
        assert t.built == 0
        assert script.text(t) ==~ /waited 5m \d+s, never started/
    }

    @Test
    void setsTheDescription() {
        binding.getVariable('currentBuild').startTimeInMillis = System.currentTimeMillis() - 90_000
        script.started()
        script.describe()
        assert binding.getVariable('currentBuild').description ==~ /waited 1m \d+s, built in 0s/
    }
}
