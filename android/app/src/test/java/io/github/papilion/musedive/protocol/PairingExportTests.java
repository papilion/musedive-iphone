package io.github.papilion.musedive.protocol;

import static org.junit.Assert.*;
import io.github.papilion.musedive.core.Json;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import org.junit.Test;

/** Pairing export stays import-shaped, complete-or-nothing, and UI-only. */
public class PairingExportTests {

    private static PairingRecord sample(boolean sdk) {
        PairingRecord r = new PairingRecord();
        r.node_id = "node-test-1";
        r.access_token = "test-access";
        r.refresh_token = "test-refresh";
        r.username = "tester";
        r.api_url = "https://api.muse.ai";
        r.api_url_v2 = "https://api.muse.ai";
        r.noise_host = "hatch.metaaivm.com";
        r.preferred_vm_id = "vm-1";
        r.sdk_token = sdk ? "mgst_test" : null;
        return r;
    }

    @Test public void exportRoundTripsThroughTheImportParser() throws Exception {
        PairingRecord back = PairingRecord.fromJson(PairingExport.json(sample(true)));
        assertEquals("node-test-1", back.node_id);
        assertEquals("test-access", back.access_token);
        assertEquals("test-refresh", back.refresh_token);
        assertEquals("tester", back.username);
        assertEquals("https://api.muse.ai", back.api_url);
        assertEquals("https://api.muse.ai", back.api_url_v2);
        assertEquals("hatch.metaaivm.com", back.noise_host);
        assertEquals("vm-1", back.preferred_vm_id);
        assertEquals("mgst_test", back.sdk_token);
    }

    @Test public void exportCarriesExactlyTheImportKeys() {
        Map<String, Object> with = Json.asObj(Json.parse(PairingExport.json(sample(true))));
        assertEquals(new HashSet<>(Arrays.asList("node_id", "access_token", "refresh_token",
                "username", "api_url", "api_url_v2", "noise_host", "preferred_vm_id",
                "sdk_token")), with.keySet());
        Map<String, Object> without = Json.asObj(Json.parse(PairingExport.json(sample(false))));
        assertEquals(8, without.size());
        assertFalse(without.containsKey("sdk_token"));
    }

    @Test public void incompletePairingExportsNothing() {
        assertNull(PairingExport.json(null));
        PairingRecord r = sample(true); r.node_id = "";
        assertNull(PairingExport.json(r));
        r = sample(true); r.access_token = "";
        assertNull(PairingExport.json(r));
        r = sample(true); r.refresh_token = null;
        assertNull(PairingExport.json(r));
    }

    @Test public void pickerDefaultsAreJson() {
        assertEquals("musedive-pairing.json", PairingExport.FILE_NAME);
        assertEquals("application/json", PairingExport.MIME_TYPE);
    }

    @Test public void noRemoteCommandCanExportThePairing() {
        for (String name : Commands.registered().keySet()) {
            assertFalse(name, name.toLowerCase().contains("export"));
            assertFalse(name, name.toLowerCase().contains("pairing"));
            assertFalse(name, name.toLowerCase().contains("credential"));
            assertFalse(name, name.toLowerCase().contains("token"));
        }
        assertNull(Commands.timeoutSeconds("pairing.export"));
        assertNull(Commands.timeoutSeconds("device.export_pairing"));
    }
}
