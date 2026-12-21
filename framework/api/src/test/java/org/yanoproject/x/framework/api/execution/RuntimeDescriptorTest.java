package org.yanoproject.x.framework.api.execution;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RuntimeDescriptorTest {

    private static RuntimeDescriptor descriptor(String engineVersion, String fingerprintVersion) {
        TreeMap<String, String> fingerprint = new TreeMap<>();
        fingerprint.put("runtime.id", "demo");
        fingerprint.put("metering.unit", "steps");
        if (fingerprintVersion != null) {
            fingerprint.put("engine.version", fingerprintVersion);
        }
        return new RuntimeDescriptor("demo", "Demo engine", engineVersion, new MeteringModel("steps", true, false),
                MemoryModel.NOT_ENFORCED, Set.of(1), Set.of("text/javascript"), fingerprint);
    }

    /** A new engine version must change the fingerprint, so the fingerprint carries the version it reports. */
    @Test
    void fingerprintCarriesTheEngineVersion() {
        assertDoesNotThrow(() -> descriptor("2", "2"));
        assertThrows(IllegalArgumentException.class, () -> descriptor("2", "1"));
        assertThrows(IllegalArgumentException.class, () -> descriptor("2", null));
    }
}
