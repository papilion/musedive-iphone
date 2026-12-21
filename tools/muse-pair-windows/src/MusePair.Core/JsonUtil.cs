using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace MusePair.Core
{
    /// <summary>
    /// Minimal JSON access over System.Text.Json.Nodes, mirroring the Android
    /// core.Json semantics the protocol relies on: numbers stay numbers,
    /// a missing or non-string value is not a string.
    /// </summary>
    internal static class JsonUtil
    {
        // Relaxed escaping keeps non-ASCII (e.g. a Korean username) and
        // characters like '+' readable; quotes, backslash and control
        // characters are still escaped, so the output is valid JSON.
        private static readonly JsonSerializerOptions Compact = new JsonSerializerOptions
        {
            Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
        };

        internal static string Stringify(JsonNode node)
        {
            return node.ToJsonString(Compact);
        }

        /// <summary>The string value of a key, or null when missing / not a JSON string.</summary>
        internal static string? GetString(JsonObject obj, string key)
        {
            JsonNode? node;
            if (!obj.TryGetPropertyValue(key, out node))
            {
                return null;
            }
            return AsString(node);
        }

        internal static string? AsString(JsonNode? node)
        {
            JsonValue? value = node as JsonValue;
            string? s;
            if (value != null && value.TryGetValue<string>(out s))
            {
                return s;
            }
            return null;
        }

        internal static string Str(JsonObject obj, string key, string fallback)
        {
            return GetString(obj, key) ?? fallback;
        }

        /// <summary>
        /// True only for a JSON number (never a numeric string), whether the
        /// node came from parsed text or was built in code. Java checked
        /// <c>v instanceof Number</c> and then intValue(), which truncates.
        /// </summary>
        internal static bool TryGetNumber(JsonNode? node, out double number)
        {
            number = 0;
            JsonValue? value = node as JsonValue;
            if (value == null)
            {
                return false;
            }

            JsonElement element;
            if (value.TryGetValue<JsonElement>(out element))
            {
                if (element.ValueKind != JsonValueKind.Number)
                {
                    return false;
                }
                number = element.GetDouble();
                return true;
            }

            int i;
            if (value.TryGetValue<int>(out i))
            {
                number = i;
                return true;
            }
            long l;
            if (value.TryGetValue<long>(out l))
            {
                number = l;
                return true;
            }
            double d;
            if (value.TryGetValue<double>(out d))
            {
                number = d;
                return true;
            }
            return false;
        }
    }
}
