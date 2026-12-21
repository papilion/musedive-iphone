package io.github.papilion.musedive.protocol;

import io.github.papilion.musedive.core.Json;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// Constants/fields match upstream MusePairing.swift (Muse Gadget SDK, Apache-2.0). New code.
public final class PairingRecord {
    public String node_id = "", access_token = "", refresh_token = "", username = "",
            api_url = "", api_url_v2 = BleConstants.DEFAULT_API_BASE,
            noise_host = BleConstants.DEFAULT_NOISE_HOST, preferred_vm_id = "";
    public String sdk_token;   // nullable

    public static PairingRecord fromJson(String json) throws Exception {
        Map<String, Object> m = Json.asObj(Json.parse(json.trim()));
        PairingRecord r = new PairingRecord();
        r.node_id = req(m, "node_id"); r.access_token = req(m, "access_token");
        r.refresh_token = req(m, "refresh_token");
        r.username = Json.str(m, "username", "");
        r.api_url = Json.str(m, "api_url", "");
        r.api_url_v2 = Json.str(m, "api_url_v2", BleConstants.DEFAULT_API_BASE);
        r.noise_host = Json.str(m, "noise_host", BleConstants.DEFAULT_NOISE_HOST);
        r.preferred_vm_id = Json.str(m, "preferred_vm_id", "");
        r.sdk_token = m.get("sdk_token") instanceof String ? (String) m.get("sdk_token") : null;
        return r;
    }
    private static String req(Map<String, Object> m, String k) throws Exception {
        if (!(m.get(k) instanceof String)) throw new Exception("missing " + k);
        return (String) m.get(k);
    }
    public String toJson() {
        Map<String, Object> m = Json.obj("node_id", node_id, "access_token", access_token,
                "refresh_token", refresh_token, "username", username, "api_url", api_url,
                "api_url_v2", api_url_v2, "noise_host", noise_host, "preferred_vm_id", preferred_vm_id);
        if (sdk_token != null) m.put("sdk_token", sdk_token);
        return Json.stringify(m);
    }
    /** Never log the record itself. */
    @Override public String toString() { return "PairingRecord(" + node_id + ")"; }

    public static final class BleConstants {
        public static final String SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c";
        public static final String RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01";
        public static final String TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c";
        public static final String DEFAULT_API_BASE = "https://api.muse.ai";
        public static final String DEFAULT_NOISE_HOST = "hatch.metaaivm.com";
        public static final String FIRMWARE_VERSION = "1.0.0";
        static final Set<String> ALLOWED_API = new HashSet<>(Arrays.asList(
                "https://api.muse.ai", "https://hatch-api.meta.ai"));
        static final Set<String> ALLOWED_NOISE = new HashSet<>(Arrays.asList("hatch.metaaivm.com"));
        private BleConstants() {}
    }

    public static final class ServerHosts {
        private ServerHosts() {}
        public static boolean apiAllowed(String u) { return u == null || u.isEmpty() || BleConstants.ALLOWED_API.contains(u); }
        public static boolean noiseAllowed(String h) { return h == null || h.isEmpty() || BleConstants.ALLOWED_NOISE.contains(h); }
        public static String apiRoot(String v2) {
            String c = apiAllowed(v2) && v2 != null && !v2.isEmpty() ? v2 : BleConstants.DEFAULT_API_BASE;
            return c.endsWith("/") ? c.substring(0, c.length() - 1) : c;
        }
        public static String noiseHost(String saved) {
            return saved != null && !saved.isEmpty() && noiseAllowed(saved) ? saved : BleConstants.DEFAULT_NOISE_HOST;
        }
    }

    public static final class Vm {
        public String vmId = "", vmName = "", vmUrl = "", vmAuthToken = ""; public boolean isDefault;
    }
    public static final class VmSelector {
        private VmSelector() {}
        public static String sessionId(Vm vm) {
            if (!vm.vmId.isEmpty()) return vm.vmId;
            int i = vm.vmUrl.indexOf("://"); if (i < 0) return "";
            String host = vm.vmUrl.substring(i + 3);
            int dot = host.indexOf('.'); if (dot < 0) return "";
            String label = host.substring(0, dot);
            return label.matches("[A-Za-z0-9-]+") ? label : "";
        }
        /** @return {vm, sessionId} or null: preferred id, else default, else first valid. */
        public static Object[] select(List<Vm> vms, String preferred) {
            Vm first = null, def = null; String firstId = null, defId = null;
            for (Vm vm : vms) {
                String sid = sessionId(vm); if (sid.isEmpty()) continue;
                if (preferred != null && !preferred.isEmpty() && sid.equals(preferred)) return new Object[]{vm, sid};
                if (first == null) { first = vm; firstId = sid; }
                if (def == null && vm.isDefault) { def = vm; defId = sid; }
            }
            if (def != null) return new Object[]{def, defId};
            return first == null ? null : new Object[]{first, firstId};
        }
        public static String sanitizePreferredVm(Object v) {
            if (!(v instanceof String)) return "";
            String s = (String) v;
            if (s.isEmpty() || s.length() > 64) return "";
            for (char c : s.toCharArray()) if (c < 0x21 || c > 0x7E) return "";
            return s;
        }
    }
}
