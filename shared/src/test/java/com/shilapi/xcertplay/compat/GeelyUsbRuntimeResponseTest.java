package com.shilapi.xcertplay.compat;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Faithful code-level reproducer + regression for the car-observed symptom "USB自动准备失败:
 * runtime_no_verified_response" (retained UI dump step01-current.xml, v38 SDK18/C3ALFUS/H53).
 *
 * The symptom is produced by GeelyUsbOemBridge.parseRuntimeResult when the runtime helper's captured
 * stdout contains NO recognised GEELY_RUNTIME line (empty or garbled). Since the helper self-normalises
 * its failure reason to [a-z_], that means the helper never printed a token — i.e. an Error escaped its
 * catch or the deadline watchdog halted it silently. These tests pin that behaviour and verify the new
 * diagnostics: an empty vs non-empty discriminator on the generic message, and that the now-emitted
 * watchdog/Error reasons surface as REAL reasons instead of the generic no-response.
 *
 * This is NOT a physical reproduction: the true on-car cause is not establishable from retained evidence
 * (no logcat was captured). See CHECKPOINT.md for the parked-car evidence plan.
 */
public class GeelyUsbRuntimeResponseTest {

    private String reasonOf(String captured) {
        try {
            String ok = GeelyUsbOemBridge.parseRuntimeResult(captured);
            return "OK:" + ok;
        } catch (IOException failure) {
            return failure.getMessage();
        }
    }

    @Test public void emptyHelperOutputReproducesTheGenericSymptomWithAnEmptyDiscriminator() {
        // Reproduces the car symptom: no captured stdout -> generic response, now tagged "empty"
        // (distinguishes a halted/crashed helper that printed nothing from garbled output).
        assertEquals("runtime_no_verified_response:empty", reasonOf(""));
        assertEquals("runtime_no_verified_response:empty", reasonOf(null));
    }

    @Test public void nonEmptyButUnparsedOutputIsTaggedWithItsLength() {
        assertEquals("runtime_no_verified_response:unparsed_13", reasonOf("random noise."));
    }

    @Test public void recognisedSuccessTokensAreReturned() {
        assertEquals("OK:ready", reasonOf("GEELY_RUNTIME_OK:ready"));
        assertEquals("OK:enumeration-reset",
                reasonOf("log line\nGEELY_RUNTIME_OK:enumeration-reset\ntrailing"));
        assertEquals("OK:boot-role-recovered", reasonOf("GEELY_RUNTIME_OK:boot-role-recovered"));
    }

    @Test public void recognisedFailureReasonsAreSurfacedNotMaskedAsNoResponse() {
        assertEquals("runtime_expired", reasonOf("GEELY_RUNTIME_FAILED:runtime_expired"));
        // New: the deadline watchdog and Error paths now print a token, so they surface as real reasons
        // on the next car run instead of the invisible generic no-response.
        assertEquals("runtime_deadline_halt", reasonOf("GEELY_RUNTIME_FAILED:runtime_deadline_halt"));
        assertEquals("runtime_error", reasonOf("GEELY_RUNTIME_FAILED:runtime_error"));
    }
}
