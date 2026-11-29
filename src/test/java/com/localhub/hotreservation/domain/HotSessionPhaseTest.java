package com.localhub.hotreservation.domain;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

class HotSessionPhaseTest {
    @ParameterizedTest
    @CsvSource(textBlock = """
            # phase, user commands, consume, attach, draining, leaving, inactive
            PENDING,           false, false, false, false, false, true
            INITIALIZING,      false, true,  true,  false, false, false
            READY,             true,  true,  true,  false, false, false
            DRAINING,          true,  true,  true,  true,  false, false
            PAUSED,            false, true,  true,  false, false, false
            RECOVERY_DRAINING, true,  true,  true,  true,  false, false
            RECOVERED,         false, true,  true,  false, false, false
            REMOVAL_DRAINING,  true,  true,  true,  true,  true,  false
            DISABLING,         false, true,  false, false, true,  false
            DISABLED,          false, false, false, false, false, true
            RETIRING,          false, false, false, false, true,  false
            RETIRED,           false, false, false, false, false, true
            """)
    void preservesPhaseGroups(HotSessionPhase phase, boolean userCommands, boolean consume, boolean attach,
                              boolean draining, boolean leaving, boolean inactive) {
        assertAll(
                () -> assertEquals(userCommands, phase.acceptsUserCommands(), "user commands"),
                () -> assertEquals(consume, phase.canConsume(), "consume"),
                () -> assertEquals(attach, phase.canAttach(), "attach"),
                () -> assertEquals(draining, phase.isDraining(), "draining"),
                () -> assertEquals(leaving, phase.isLeaving(), "leaving"),
                () -> assertEquals(inactive, phase.isInactive(), "inactive"));
    }
}
