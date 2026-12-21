namespace MusePair.Core
{
    /// <summary>
    /// BLE / server constants. Values match upstream MusePairing.swift
    /// (Muse Gadget SDK, Apache-2.0) via the verified Android port
    /// (PairingRecord.BleConstants). New code.
    /// </summary>
    public static class BleConstants
    {
        public const string ServiceUuid = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c";
        public const string RxUuid = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01";
        public const string TxUuid = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c";
        public const string DefaultApiBase = "https://api.muse.ai";
        public const string DefaultNoiseHost = "hatch.metaaivm.com";
        public const string FirmwareVersion = "1.0.0";
    }
}
