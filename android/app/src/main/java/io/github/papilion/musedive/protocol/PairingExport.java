package io.github.papilion.musedive.protocol;

/**
 * The one deliberate way a pairing record leaves this phone: the user, in
 * the app's own UI, confirms a credential warning and picks a file with the
 * system document picker (see MainActivity). This class only shapes that
 * file; it is not reachable from any gadget command. Commands.registered()
 * has no pairing/export command, MuseBridge exposes the JSON only to the
 * activity, and remote commands cannot operate MuseDive's own package at
 * all (AppPolicy), so there is no remote path to the button either.
 *
 * <p>The file is exactly the pairing JSON the import paths already accept
 * - same keys, nothing added, no wrapper - so "Import from file" reads it
 * back unchanged. It is plaintext credentials: whoever holds it can act as
 * this device until the tokens rotate or the device is removed. The UI
 * says so before the picker opens, and nothing here logs the record.
 */
public final class PairingExport {
    public static final String FILE_NAME = "musedive-pairing.json";
    public static final String MIME_TYPE = "application/json";

    private PairingExport() {}

    /**
     * @return the import-shaped pairing JSON, or null when there is no
     *         complete pairing to export (never a partial credential file).
     */
    public static String json(PairingRecord r) {
        if (r == null || empty(r.node_id) || empty(r.access_token) || empty(r.refresh_token)) {
            return null;
        }
        return r.toJson();
    }

    private static boolean empty(String s) { return s == null || s.isEmpty(); }
}
