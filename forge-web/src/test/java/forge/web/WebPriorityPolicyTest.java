package forge.web;

import forge.game.phase.PhaseType;
import forge.util.Localizer;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import static org.testng.Assert.*;

public class WebPriorityPolicyTest {
    @BeforeClass public void initializeLanguage() {
        Localizer.getInstance().initialize("en-US", "../forge-gui/res/languages");
    }
    @Test public void fullControlStopsEveryPhaseAndEveryStackState() {
        for (PhaseType phase : PhaseType.values()) for (int flags = 0; flags < 64; flags++) {
            assertFalse(WebPriorityPolicy.shouldPass(true, bit(flags, 0), bit(flags, 1),
                    bit(flags, 2), phase, bit(flags, 3), bit(flags, 4), bit(flags, 5)), phase.name());
        }
    }

    @Test public void explicitStopsAndFloatingManaNeverGetSkipped() {
        for (PhaseType phase : PhaseType.values()) for (int flags = 0; flags < 16; flags++) {
            for (int reason = 0; reason < 2; reason++) {
                assertFalse(WebPriorityPolicy.shouldPass(false, reason == 0, reason == 1,
                        bit(flags, 0), phase, bit(flags, 1), bit(flags, 2), bit(flags, 3)), phase.name());
            }
        }
    }

    @Test public void mainPhasesAllowStartingAnUnaffordableCast() {
        for (PhaseType phase : new PhaseType[]{PhaseType.MAIN1, PhaseType.MAIN2}) {
            assertFalse(WebPriorityPolicy.shouldPass(false, false, false, true, phase, true, false, false));
            assertFalse(WebPriorityPolicy.shouldPass(false, false, false, true, phase, true, false, true));
            assertTrue(WebPriorityPolicy.shouldPass(false, false, false, false, phase, true, false, false));
        }
    }

    @Test public void opponentSpellsAndEmptyStackResponsesKeepPriority() {
        for (PhaseType phase : PhaseType.values()) for (boolean ownTurn : new boolean[]{false, true}) {
            assertFalse(WebPriorityPolicy.shouldPass(false, false, false, ownTurn, phase, false, false, true));
            assertFalse(WebPriorityPolicy.shouldPass(false, false, false, ownTurn, phase, true, false, true));
        }
    }

    @Test public void ownSpellsResolveAndUnavailableResponsesPass() {
        for (PhaseType phase : PhaseType.values()) {
            assertTrue(WebPriorityPolicy.shouldPass(false, false, false, true, phase, false, true, true));
            assertTrue(WebPriorityPolicy.shouldPass(false, false, false, false, phase, false, false, false));
            assertTrue(WebPriorityPolicy.shouldPass(false, false, false, false, phase, true, false, false));
        }
    }

    @Test public void unknownPhaseDoesNotPass() {
        assertFalse(WebPriorityPolicy.shouldPass(false, false, false, false, null, true, false, false));
    }

    private static boolean bit(int flags, int index) { return (flags & (1 << index)) != 0; }
}
