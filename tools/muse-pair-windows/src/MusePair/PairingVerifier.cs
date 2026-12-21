using System.Net.Http.Headers;
using System.Text.Json;
using MusePair.Core;

// Android판 MuseBridge.verifyPairing과 같은 검사:
//   GET {ApiRoot(api_url_v2)}/fetch_vms
//   Authorization: Bearer <access_token>, X-API-Version: 1.0.0
//   200이고 본문에 vm_list 배열이 있어야 통과.
// 다른 점 하나: 실패 이유를 버리지 않는다. 상태 코드와 서버가 준 이유
// 코드/메시지를 함께 돌려줘서 화면에 그대로 보여 준다. 토큰은 어디에도
// 적지 않는다.

internal static class PairingVerifier
{
    public static async Task<(bool Ok, string Reason)> VerifyAsync(PairingRecord record)
    {
        string url = ServerHosts.ApiRoot(record.ApiUrlV2) + "/fetch_vms";
        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", record.AccessToken);
        request.Headers.TryAddWithoutValidation("X-API-Version", "1.0.0");
        request.Headers.UserAgent.ParseAdd($"muse-pair-windows/{Program.Version}");

        HttpResponseMessage response;
        string body;
        try
        {
            response = await http.SendAsync(request);
            body = await response.Content.ReadAsStringAsync();
        }
        catch (Exception ex)
        {
            return (false, $"요청 자체가 실패했습니다: {ex.GetType().Name} {ex.Message} ({url})");
        }

        using (response)
        {
            int status = (int)response.StatusCode;
            if (status != 200)
                return (false, $"HTTP {status} {response.ReasonPhrase}{ServerReason(body)}");
            try
            {
                using JsonDocument doc = JsonDocument.Parse(body);
                if (doc.RootElement.ValueKind == JsonValueKind.Object
                    && doc.RootElement.TryGetProperty("vm_list", out JsonElement vms)
                    && vms.ValueKind == JsonValueKind.Array)
                {
                    return (true, $"HTTP 200, vm_list {vms.GetArrayLength()}개");
                }
                return (false, $"HTTP 200이지만 vm_list 배열이 없습니다{ServerReason(body)}");
            }
            catch (JsonException ex)
            {
                return (false, $"HTTP 200이지만 JSON이 아닙니다: {ex.Message}");
            }
        }
    }

    /// <summary>서버 본문에서 이유 코드/메시지만 짧게 뽑는다. 본문 전체는 적지 않는다.</summary>
    private static string ServerReason(string body)
    {
        try
        {
            using JsonDocument doc = JsonDocument.Parse(body);
            if (doc.RootElement.ValueKind != JsonValueKind.Object) return "";
            var parts = new List<string>();
            foreach (string key in new[] { "error", "code", "reason", "message", "detail" })
            {
                if (doc.RootElement.TryGetProperty(key, out JsonElement v)
                    && v.ValueKind == JsonValueKind.String)
                {
                    string s = v.GetString() ?? "";
                    if (s.Length > 0) parts.Add($"{key}={(s.Length > 160 ? s[..160] + "…" : s)}");
                }
            }
            return parts.Count > 0 ? " (" + string.Join(", ", parts) + ")" : "";
        }
        catch (JsonException)
        {
            return "";
        }
    }
}
