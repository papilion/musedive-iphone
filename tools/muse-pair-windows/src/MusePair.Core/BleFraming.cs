using System;
using System.Collections.Generic;

namespace MusePair.Core
{
    /// <summary>
    /// BLE chunk framing, upstream MuseBLEFraming/MuseBLEChunkAssembler:
    /// 0xFE, index, total. Same limits and reset rules as the Android port.
    /// </summary>
    public static class BleFraming
    {
        public const int ChunkMagic = 0xFE;
        public const int Header = 3;
        public const int MaxPacket = 160;
        public const int MaxChunks = 255;
        public const int MaxMessage = 8192;

        /// <summary>
        /// Split one whole message into notify-sized packets for the given ATT MTU.
        /// Throws when the message needs more than 255 chunks.
        /// </summary>
        public static List<byte[]> EncodeChunks(byte[] data, int mtu)
        {
            int notifyMax = Math.Min(mtu > 3 ? mtu - 3 : 20, MaxPacket);
            int usable = Math.Max(1, notifyMax - Header);
            var outPackets = new List<byte[]>();
            if (data.Length == 0)
            {
                outPackets.Add(new byte[] { (byte)ChunkMagic, 0, 1 });
                return outPackets;
            }
            int total = (data.Length + usable - 1) / usable;
            if (total > MaxChunks)
            {
                throw new Exception("error_payload_too_large");
            }
            for (int i = 0; i < total; i++)
            {
                int start = i * usable;
                int length = Math.Min(usable, data.Length - start);
                var p = new byte[Header + length];
                p[0] = (byte)ChunkMagic;
                p[1] = (byte)i;
                p[2] = (byte)total;
                Array.Copy(data, start, p, Header, length);
                outPackets.Add(p);
            }
            return outPackets;
        }

        /// <summary>Reassembles one RX stream. One instance per connection; not thread-safe.</summary>
        public sealed class Assembler
        {
            private readonly int _maxBytes;
            private byte[] _buf = new byte[0];
            private int _total;
            private int _next;

            public Assembler()
                : this(MaxMessage)
            {
            }

            public Assembler(int maxBytes)
            {
                _maxBytes = maxBytes;
            }

            public void Reset()
            {
                _buf = new byte[0];
                _total = 0;
                _next = 0;
            }

            /// <summary>
            /// The complete message, the packet itself when unframed, or null
            /// while assembling or after an invalid packet (state reset).
            /// </summary>
            public byte[]? Feed(byte[] packet)
            {
                if (packet.Length < Header || packet[0] != (byte)ChunkMagic)
                {
                    return packet;
                }
                int index = packet[1];
                int tot = packet[2];
                int fragLength = packet.Length - Header;
                if (tot == 0)
                {
                    Reset();
                    return null;
                }
                if (index == 0 || tot != _total)
                {
                    Reset();
                    _total = tot;
                }
                if (index != _next || index >= _total)
                {
                    Reset();
                    return null;
                }
                if (_buf.Length + fragLength > _maxBytes)
                {
                    Reset();
                    return null;
                }
                var n = new byte[_buf.Length + fragLength];
                Array.Copy(_buf, 0, n, 0, _buf.Length);
                Array.Copy(packet, Header, n, _buf.Length, fragLength);
                _buf = n;
                _next = index + 1;
                if (_next < _total)
                {
                    return null;
                }
                byte[] msg = _buf;
                Reset();
                return msg;
            }
        }
    }
}
