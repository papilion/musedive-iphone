using System.Text;
using System.Text.Json.Nodes;
using MuseDive.Core;

namespace MuseDive.Core.Tests;

/// <summary>
/// Console test runner, no NuGet packages. Prints one line per test and exits
/// 1 on any failure. Protocol vectors: RFC 7748 X25519, Noise XX initiator/
/// responder round trip (same shape as Android ProtocolVectorTests), control
/// framing, chunk split/assembly. Plus plan parser, policy, brief filter,
/// plan executor and command dispatch against a fake desktop. All tokens here
/// are test fakes.
/// </summary>
internal static class Program
{
    private static int Main()
    {
        var tests = new List<(string Name, Action Run)>
        {
            ("x25519 RFC 7748 vector", X25519Vector),
            ("noise XX handshake + transport round trip", NoiseRoundTrip),
            ("noise chunk split/assembly + control framing", NoiseFraming),
            ("noise tampered ciphertext rejected", NoiseTamper),
            ("pairing record JSON round trip + required keys", PairingRecordJson),
            ("vm selector preferred/default/first", VmSelectorRules),
            ("server host allow-list", ServerHostRules),
            ("commands: 12 registered, plan rule first", CommandsShape),
            ("plan parser: examples taught in guide parse", PlanExamples),
            ("plan parser: errors carry reason + line", PlanErrors),
            ("plan render round trip", PlanRender),
            ("policy: finance/auth blocked by default, toggle off allows", PolicyFinance),
            ("policy: own window always blocked, escapes allowed", PolicyOwnAndEscape),
            ("policy: confirm labels", PolicyConfirm),
            ("brief filter: prose omitted, interactive kept, dedupe", BriefFilter),
            ("ocr fallback: sparse UIA triggers, rich UIA does not", OcrTrigger),
            ("ocr fallback: merge adds body, UIA wins duplicates, SEE matches", OcrMerge),
            ("executor: batch plan verified with per-step ms", ExecutorBatch),
            ("executor: missing label stops, screen returned", ExecutorMissingLabel),
            ("executor: ambiguous label stops without clicking", ExecutorAmbiguous),
            ("executor: confirm label stops before tap", ExecutorConfirm),
            ("executor: finance window blocked mid-plan", ExecutorPolicy),
            ("executor: scroll until finds below-fold label", ExecutorScrollUntil),
            ("executor: not armed does nothing", ExecutorNotArmed),
            ("executor: SEE foreground drift reports cause", ExecutorSeeDrift),
            ("handler: tap by label returns brief + timings", HandlerTap),
            ("handler: type Korean + enter, committed read-back", HandlerType),
            ("handler: right click, key combo, drag, scroll", HandlerInputs),
            ("handler: blocked window refuses screen + tap, home escapes", HandlerPolicy),
            ("handler: open then tap in one call", HandlerOpenThen),
            ("handler: health + guide answer while disarmed shape", HandlerHealthGuide),
            ("handler: blocked final snapshot texts stripped", HandlerBlockedSnapshot),
            ("executor: disarm during tap search stops click", ExecutorDisarmBeforeClick),
            ("slider finder: track+handle, progress bar rejected", SliderFind),
            ("slider finder: two alike ambiguous, region narrows", SliderAmbiguous),
            ("handler: hover glides without clicking", HandlerHover),
            ("handler: slider drag to right end verified", HandlerSlider),
            ("handler: slider not found presses nothing", HandlerSliderMissing),
            ("executor: HOVER + SLIDE + SEE plan verified", ExecutorHoverSlide),
            ("slider finder: clipped seek bar rejected, anchor picks panel slider", SliderSeekBarClipped),
            ("handler: slider retries until track stable", HandlerSliderRetry),
            ("executor: TAP speed + SLIDE EXPECT plan verified", ExecutorTapSlideExpect),
            ("slider finder: Netflix white-on-white handle, progress rejected", SliderNetflixWhite),
            ("executor: SLIDE track-click fallback with EXPECT", ExecutorSlideFallback),
            ("executor: SLIDE fallback after transient ambiguity, reverse", ExecutorSlideFallbackTransient),
            ("executor: SLIDE reopens panel toggled shut by TAP", ExecutorSlidePanelToggle),
        };
        int failures = 0;
        foreach ((string name, Action run) in tests)
        {
            try
            {
                run();
                Console.WriteLine("PASS " + name);
            }
            catch (Exception e)
            {
                failures++;
                Console.WriteLine("FAIL " + name + ": " + e.Message);
            }
        }
        Console.WriteLine((tests.Count - failures) + "/" + tests.Count + " passed");
        return failures == 0 ? 0 : 1;
    }

    // ------------------------------------------------------------------ assert

    private static void Eq<T>(T expected, T actual, string what)
    {
        if (!EqualityComparer<T>.Default.Equals(expected, actual))
            throw new Exception(what + ": expected <" + expected + "> got <" + actual + ">");
    }

    private static void True(bool condition, string what)
    {
        if (!condition) throw new Exception("expected true: " + what);
    }

    private static void BytesEq(byte[] expected, byte[] actual, string what)
    {
        if (!expected.SequenceEqual(actual))
            throw new Exception(what + ": bytes differ ("
                + Convert.ToHexString(expected) + " vs " + Convert.ToHexString(actual) + ")");
    }

    // ------------------------------------------------------------------ protocol

    private static void X25519Vector()
    {
        // RFC 7748 section 6.1 (Alice/Bob): public keys and shared secret.
        byte[] alicePriv = Convert.FromHexString(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        byte[] alicePub = Convert.FromHexString(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a");
        // Second keypair is a fixed arbitrary key: DH symmetry check only.
        byte[] bobPriv = Convert.FromHexString(
            "5dab087eb51d4a1a2c2b0e0f0a0b0c0d0e0f101112131415161718191a1b1c1d");
        BytesEq(alicePub, X25519.PublicKey(alicePriv), "alice public key");
        byte[] bobPub = X25519.PublicKey(bobPriv);
        BytesEq(X25519.Agree(alicePriv, bobPub), X25519.Agree(bobPriv, alicePub),
            "dh symmetry");
    }

    private static void NoiseRoundTrip()
    {
        var initiator = new Noise.Initiator();
        initiator.Initialize();
        var responder = new Noise.Responder(Encoding.UTF8.GetBytes("hello"));
        responder.Initialize();
        byte[] m1 = initiator.WriteMessage1();
        byte[] m2 = responder.ReadMessage1AndWriteMessage2(m1);
        byte[] payload = initiator.ReadMessage2(m2);
        Eq("hello", Encoding.UTF8.GetString(payload), "msg2 payload");
        byte[] m3 = initiator.WriteMessage3();
        responder.ReadMessage3(m3);
        BytesEq(initiator.HandshakeHash(), responder.HandshakeHash(), "handshake hash");

        Noise.Transport client = initiator.Split();
        Noise.CipherState[] serverCiphers = responder.SplitCiphers();
        var server = new Noise.Transport(serverCiphers[0], serverCiphers[1]);

        // Client -> server request frame.
        Noise.Sent sent = client.StartStream("POST", "/api/gadget/control",
            Noise.ServiceGadget, null);
        Noise.Frame? req = null;
        foreach (byte[] f in sent.Frames) req = server.DecryptRequestFrame(f) ?? req;
        True(req != null, "request frame decoded");
        Eq("request", req!.Kind, "request kind");
        Eq("/api/gadget/control", req.Path, "request path");
        Eq(sent.StreamId, req.StreamId, "stream id");

        // Server -> client response frame with control payload.
        var control = new JsonObject { ["method"] = "link.result", ["ok"] = true };
        var respFrame = new Noise.Frame
        {
            StreamId = sent.StreamId,
            Kind = "response",
            Status = 200,
            Body = Noise.EncodeControl(control),
            EndBody = false,
        };
        Noise.Frame? resp = null;
        foreach (byte[] f in server.EncryptResponseFrame(respFrame))
            resp = client.DecryptFrame(f) ?? resp;
        True(resp != null, "response frame decoded");
        Eq(200, resp!.Status, "response status");
        var decoder = new Noise.ControlDecoder();
        List<JsonObject> msgs = decoder.Feed(resp.Body);
        Eq(1, msgs.Count, "control messages");
        Eq("link.result", JsonUtil.Str(msgs[0], "method", ""), "control method");
    }

    private static void NoiseFraming()
    {
        // Chunk split at the 65489 boundary reassembles in order.
        byte[] big = new byte[Noise.MaxChunkPayload * 2 + 17];
        new Random(42).NextBytes(big);
        List<byte[]> chunks = Noise.Split(big, 12345);
        Eq(3, chunks.Count, "chunk count");
        var decoder = new Noise.FrameDecoder();
        byte[]? whole = null;
        foreach (byte[] c in chunks) whole = decoder.Decode(c) ?? whole;
        BytesEq(big, whole!, "reassembled payload");

        // Control framing: two messages in one feed, one split across feeds.
        byte[] a = Noise.EncodeControl(new JsonObject { ["n"] = 1 });
        byte[] b = Noise.EncodeControl(new JsonObject { ["n"] = 2 });
        var cd = new Noise.ControlDecoder();
        Eq(0, cd.Feed(a.AsSpan(0, 3).ToArray()).Count, "partial header waits");
        List<JsonObject> msgs = cd.Feed(a.AsSpan(3).ToArray().Concat(b).ToArray());
        Eq(2, msgs.Count, "both control messages");
    }

    private static void NoiseTamper()
    {
        var initiator = new Noise.Initiator();
        initiator.Initialize();
        var responder = new Noise.Responder(null);
        responder.Initialize();
        byte[] m2 = responder.ReadMessage1AndWriteMessage2(initiator.WriteMessage1());
        m2[^1] ^= 0xFF;
        bool threw = false;
        try { initiator.ReadMessage2(m2); }
        catch (NoiseException) { threw = true; }
        True(threw, "tampered msg2 rejected");
    }

    private static void PairingRecordJson()
    {
        var record = new PairingRecord
        {
            NodeId = "node-1",
            AccessToken = "fake-access",
            RefreshToken = "fake-refresh",
            Username = "user",
            PreferredVmId = "vm1",
        };
        PairingRecord back = PairingRecord.FromJson(record.ToJson());
        Eq("node-1", back.NodeId, "node id");
        Eq("fake-access", back.AccessToken, "access token");
        Eq(BleConstants.DefaultApiBase, back.ApiUrlV2, "api default");
        Eq(BleConstants.DefaultNoiseHost, back.NoiseHost, "noise default");
        bool threw = false;
        try { PairingRecord.FromJson("{\"node_id\":\"x\"}"); }
        catch (Exception) { threw = true; }
        True(threw, "missing required keys rejected");
        True(!record.ToString().Contains("fake-access"), "ToString leaks no token");
    }

    private static void VmSelectorRules()
    {
        var vms = new List<Vm>
        {
            new() { VmUrl = "wss://alpha.example.com", VmAuthToken = "t1" },
            new() { VmUrl = "wss://beta.example.com", VmAuthToken = "t2", IsDefault = true },
        };
        Eq("alpha", VmSelector.Select(vms, "alpha")!.Value.SessionId, "preferred wins");
        Eq("beta", VmSelector.Select(vms, "")!.Value.SessionId, "default next");
        vms[1].IsDefault = false;
        Eq("alpha", VmSelector.Select(vms, null)!.Value.SessionId, "first valid last");
        Eq("", VmSelector.SanitizePreferredVm("bad id!"), "sanitize rejects");
        Eq("vm-1", VmSelector.SanitizePreferredVm("vm-1"), "sanitize keeps");
    }

    private static void ServerHostRules()
    {
        Eq(BleConstants.DefaultApiBase, ServerHosts.ApiRoot("https://evil.example"), "api allow-list");
        Eq("https://api.muse.ai", ServerHosts.ApiRoot("https://api.muse.ai/"), "api root trims slash");
        Eq(BleConstants.DefaultNoiseHost, ServerHosts.NoiseHost("evil.example"), "noise allow-list");
    }

    private static void CommandsShape()
    {
        JsonObject registered = Commands.Registered();
        Eq(12, registered.Count, "12 commands");
        foreach (string name in new[]
                 {
                     "camera.capture", "phone.screen", "phone.tap", "phone.type",
                     "phone.key", "phone.swipe", "phone.open", "phone.home",
                     "phone.back", "phone.run", "device.health", "device.guide",
                 })
            True(registered[name] is JsonObject, "registered " + name);
        string runDesc = JsonUtil.Str((JsonObject)registered["phone.run"]!, "description", "");
        True(runDesc.StartsWith("RULE", StringComparison.Ordinal), "plan rule first");
        True(Commands.Guide.Contains("ADVPILOT 1"), "guide teaches plans");
        True(Commands.QueueLimit(Commands.TimeoutSeconds("phone.run"), "phone.run") >= 1,
            "queue limit sane");
    }

    // ------------------------------------------------------------------ plan

    private static void PlanExamples()
    {
        PilotPlan a = PilotPlan.Parse(Commands.ExampleHomeOpen);
        Eq(3, a.Steps.Count, "home+open steps");
        PilotPlan b = PilotPlan.Parse(Commands.ExampleOpenScrollTap);
        Eq(4, b.Steps.Count, "open+scroll+tap steps");
        True(b.Steps[1].IsScrollUntil, "scroll until parsed");
        PilotPlan c = PilotPlan.Parse(
            "ADVPILOT 1\n1. OPEN 메모장\n2) TAP 파일 | File\nTYPE \"안녕 세상\"\nWAIT 0.5\nENTER\nEND");
        Eq(5, c.Steps.Count, "numbered multiline steps");
        Eq("안녕 세상", c.Steps[2].Text, "type text unquoted");
    }

    private static void PlanErrors()
    {
        ExpectPlanError("", PilotPlan.Reason.Empty);
        ExpectPlanError("OPEN 메모장; END", PilotPlan.Reason.MissingHeader);
        ExpectPlanError("ADVPILOT 2; HOME; END", PilotPlan.Reason.UnsupportedVersion);
        ExpectPlanError("ADVPILOT 1; HOME", PilotPlan.Reason.MissingEnd);
        ExpectPlanError("ADVPILOT 1; HOME; END; HOME", PilotPlan.Reason.TextAfterEnd);
        ExpectPlanError("ADVPILOT 1; FLY; END", PilotPlan.Reason.UnknownVerb);
        ExpectPlanError("ADVPILOT 1; TAP; END", PilotPlan.Reason.MissingArgument);
        ExpectPlanError("ADVPILOT 1; HOME 지금; END", PilotPlan.Reason.UnexpectedArgument);
        ExpectPlanError("ADVPILOT 1; WAIT 9; END", PilotPlan.Reason.BadNumber);
        ExpectPlanError("ADVPILOT 1; TAP " + new string('가', 41) + "; END",
            PilotPlan.Reason.LabelLength);
        var many = new StringBuilder("ADVPILOT 1");
        for (int i = 0; i < 17; i++) many.Append("; WAIT 0.2");
        many.Append("; END");
        ExpectPlanError(many.ToString(), PilotPlan.Reason.TooManySteps);
    }

    private static void ExpectPlanError(string text, PilotPlan.Reason reason)
    {
        try
        {
            PilotPlan.Parse(text);
            throw new Exception("expected ParseError " + reason + " for: " + text);
        }
        catch (PilotPlan.ParseError e)
        {
            Eq(reason, e.ReasonCode, "reason for: " + text);
        }
    }

    private static void PlanRender()
    {
        const string text =
            "ADVPILOT 1; OPEN 설정 | Settings; SCROLL UNTIL 개인 설정; TAP 개인 설정; WAIT 0.5; END";
        PilotPlan plan = PilotPlan.Parse(text);
        PilotPlan again = PilotPlan.Parse(PilotPlan.Render(plan));
        Eq(plan.Steps.Count, again.Steps.Count, "render round trip steps");
        Eq("개인 설정", again.Steps[2].Labels[0], "render keeps label");
    }

    // ------------------------------------------------------------------ policy

    private static WindowInfo Win(string title, string process) =>
        new(title, process, true, 0, 0, 800, 600, 1);

    private static void PolicyFinance()
    {
        var policy = new WindowPolicy();
        True(policy.BlockFinanceAuth, "finance block default on");
        True(policy.IsBlocked(Win("KB국민은행 인터넷뱅킹", "chrome")), "bank title blocked");
        True(policy.IsBlocked(Win("토스", "toss")), "toss blocked");
        True(policy.IsBlocked(Win("본인인증 PASS", "chrome")), "auth blocked");
        True(!policy.IsBlocked(Win("메모장", "notepad")), "notepad allowed");
        policy.BlockFinanceAuth = false;
        True(!policy.IsBlocked(Win("KB국민은행", "chrome")), "toggle off allows");
        True(policy.IsBlockedName("키움증권 영웅문") == false, "name follows toggle");
        policy.BlockFinanceAuth = true;
        True(policy.IsBlockedName("키움증권 영웅문"), "open target judged by name");
    }

    private static void PolicyOwnAndEscape()
    {
        var policy = new WindowPolicy { OwnProcess = "musedive-windows" };
        True(policy.IsBlocked(Win("MuseDive Windows", "musedive-windows")), "own blocked");
        policy.BlockFinanceAuth = false;
        True(policy.IsBlocked(Win("MuseDive Windows — 설정", "other")), "own title blocked");
        True(policy.RefusalCode("phone.home", Win("KB국민은행", "chrome")) == null,
            "home escapes");
        True(policy.RefusalCode("device.health", Win("KB국민은행", "chrome")) == null,
            "health escapes");
        policy.BlockFinanceAuth = true;
        True(policy.RefusalCode("phone.tap", Win("KB국민은행", "chrome")) != null,
            "tap refused");
        True(policy.RefusalCode("phone.tap", null) == null, "unknown foreground not blocked");
    }

    private static void PolicyConfirm()
    {
        True(WindowPolicy.NeedsConfirm("결제하기"), "pay confirm");
        True(WindowPolicy.NeedsConfirm("삭제"), "delete confirm");
        True(WindowPolicy.NeedsConfirm("Send"), "send confirm case-insensitive");
        True(!WindowPolicy.NeedsConfirm("확인"), "plain OK not confirm-gated");
        True(!WindowPolicy.NeedsConfirm("저장"), "save not confirm-gated");
    }

    private static void BriefFilter()
    {
        var items = new List<TextItem>
        {
            new("설정", 100, 50, 80, 30, Clickable: true),
            new("설정", 100, 50, 80, 30),                       // duplicate spot
            new(new string('긴', 80), 400, 200, 600, 60),       // long prose
            new("잠시만 기다려주세요", 400, 300, 200, 30),        // loading word
            new("12,000원", 400, 400, 100, 30),                 // short value
            new("스크롤 영역", 400, 500, 600, 200, Scrollable: true),
        };
        ScreenBrief.Result brief = ScreenBrief.Filter(items, full: false);
        Eq(3, brief.Rows.Count, "brief keeps interactive+loading+short");
        Eq(3, brief.Omitted, "brief omitted count");
        ScreenBrief.Result full = ScreenBrief.Filter(items, full: true);
        Eq(5, full.Rows.Count, "full keeps all but duplicate");
    }

    private static void OcrTrigger()
    {
        // Notepad++ measured shape: title only, body missing from UIA.
        var sparse = new List<TextItem> { new("제목 없음 - Notepad++", 400, 20, 300, 24) };
        True(ScreenBrief.NeedsOcrFallback(sparse, textlessDocument: false),
            "sparse UIA triggers OCR");
        True(ScreenBrief.NeedsOcrFallback(sparse, textlessDocument: true),
            "textless document triggers OCR");
        var rich = new List<TextItem>();
        for (int i = 0; i < 30; i++)
            rich.Add(new TextItem("메뉴 항목 텍스트 " + i, 100, 40 + i * 24, 160, 22,
                Clickable: true));
        True(!ScreenBrief.NeedsOcrFallback(rich, textlessDocument: false),
            "rich UIA read does not trigger OCR");
        True(ScreenBrief.NeedsOcrFallback(rich, textlessDocument: true),
            "menus plus textless document still triggers OCR");
    }

    private static void OcrMerge()
    {
        var uia = new List<TextItem>
        {
            new("제목 없음 - Notepad++", 400, 20, 300, 24),
            new("파일", 60, 48, 40, 22, Clickable: true),
        };
        var ocr = new List<TextItem>
        {
            new("파일", 62, 50, 40, 22, Source: "ocr"),          // UIA duplicate
            new("다이브 테스트", 220, 140, 180, 26, Source: "ocr"),
            new(new string('본', 60), 500, 300, 700, 26, Source: "ocr"),
        };
        List<TextItem> merged = ScreenBrief.MergeOcr(uia, ocr);
        Eq(4, merged.Count, "OCR duplicate dropped, body rows added");
        Eq("ocr", merged[2].Source, "merged body row marked ocr");
        Eq(1, ScreenBrief.ExactMatches(merged, "다이브 테스트").Count,
            "plan SEE exact-matches the OCR body line");
        ScreenBrief.Result brief = ScreenBrief.Filter(merged, full: false);
        True(brief.Rows.Any(r => r.Source == "ocr" && r.Text.Length == 60),
            "long OCR body line kept in brief");
        // Tile overlap repeats a line with a shifted centre: same text on
        // the same line collapses to one row, in merge and in filter.
        var tiled = ScreenBrief.MergeOcr(uia, new List<TextItem>
        {
            new("다이브 테스트", 220, 140, 180, 26, Source: "ocr"),
            new("다이브 테스트", 310, 148, 180, 26, Source: "ocr"),
            new("다이브 테스트", 220, 220, 180, 26, Source: "ocr"),
        });
        Eq(2, tiled.Count(r => r.Text == "다이브 테스트"),
            "same-line OCR duplicate collapsed, other line kept");
        Eq(2, ScreenBrief.Filter(tiled, full: true).Rows
                .Count(r => r.Text == "다이브 테스트"),
            "filter keeps one OCR row per line");
        // OCR spacing inside a Korean word still SEE-matches the label.
        var spaced = new List<TextItem>
            { new("다이 브 테스 트", 220, 140, 180, 26, Source: "ocr") };
        Eq(1, ScreenBrief.ExactMatches(spaced, "다이브 테스트").Count,
            "OCR row matches label ignoring spaces");
        // Phrase rows serve SEE from the full set but leave the brief.
        var phrase = new List<TextItem>
        {
            new("다이브 테스트 본문입니다", 300, 140, 300, 26, Source: "ocr"),
            new("다이브 테스트", 220, 140, 180, 26, Source: "ocr",
                ControlType: "OcrPhrase"),
        };
        Eq(1, ScreenBrief.Filter(phrase, full: false).Rows.Count,
            "brief drops OCR phrase rows");
        Eq(2, ScreenBrief.Filter(phrase, full: true).Rows.Count,
            "full keeps OCR phrase rows for SEE");
    }

    // ------------------------------------------------------------------ fake desktop

    private sealed class FakeState : IAppState
    {
        public bool Armed { get; set; } = true;
        public bool Connected => true;
        public string Status => "test";
        public WindowPolicy Policy { get; } = new() { OwnProcess = "musedive-windows" };
        public CancellationToken CancelToken => CancellationToken.None;
    }

    private sealed class FakeDesktop : IDesktop
    {
        public WindowInfo ForegroundWindow = Win("메모장", "notepad");
        public List<TextItem> Items = new()
        {
            new("파일", 40, 20, 60, 24, Clickable: true),
            new("편집", 110, 20, 60, 24, Clickable: true),
            new("저장", 180, 20, 60, 24, Clickable: true),
            new("본문 입력", 400, 300, 600, 400, Editable: true, Focused: true),
        };
        public List<string> Actions = new();
        public string Typed = "";
        public int ScrollsUntilReveal = -1;   // label appears after N scrolls
        public WindowInfo? DriftTo;           // foreground changes after 1st capture
        private int _captures;
        public string RevealLabel = "";
        public Action? OnCapture;
        private int _scrollCount;

        public WindowInfo? Foreground() => ForegroundWindow;

        public Snapshot Capture()
        {
            OnCapture?.Invoke();
            if (DriftTo != null && ++_captures > 1) ForegroundWindow = DriftTo;
            // Scrolling shifts content, like a real page (fingerprint changes).
            var items = Items.Select(i => i with { Y = i.Y - _scrollCount * 10 }).ToList();
            if (Typed.Length > 0)
                items.Add(new TextItem(Typed, 400, 300, 600, 40, Editable: true));
            if (ScrollsUntilReveal >= 0 && _scrollCount >= ScrollsUntilReveal)
                items.Add(new TextItem(RevealLabel, 200, 500, 120, 30, Clickable: true));
            return new Snapshot(1920, 1080, ForegroundWindow,
                new List<WindowInfo> { ForegroundWindow }, items,
                Settled: true, CaptureMs: 1, SettleMs: 0);
        }

        public bool WaitQuiet(int quietMs, int timeoutMs, CancellationToken cancel) => true;

        public bool FallbackTrack;   // track line only, no detectable handle
        public bool PanelToggle;     // anchor click toggles track visibility
        public bool PanelOpen = true;
        public int FallbackTrackDy;  // track row offset from y=500
        public int AmbiguousFrames = -1;   // >=0: both sliders that many frames, then none
        public void Click(int x, int y, string button, bool doubleClick, int holdMs)
        {
            Actions.Add("click " + button + " " + x + "," + y + (doubleClick ? " double" : ""));
            if (PanelToggle && Math.Abs(x - 400) <= 3 && Math.Abs(y - 500) <= 3)
                PanelOpen = !PanelOpen;
            // Estimated fallback point for anchor (400,500), frame h=800:
            // scale 0.4, target x = 400 + (-354+150*1.5)*0.4 = 348 for
            // 1.5x, 400 + (-354+150*1.0)*0.4 = 318 for 1.0x.
            if (!FallbackTrack || (PanelToggle && !PanelOpen)
                || Math.Abs(y - (500 + FallbackTrackDy)) > 3) return;
            if (Math.Abs(x - 348) <= 3 && !Items.Any(i => i.Text == "1.5x"))
                Items.Add(new TextItem("1.5x", 460, 500, 60, 30));
            if (Math.Abs(x - 318) <= 3 && !Items.Any(i => i.Text == "1.0x"))
                Items.Add(new TextItem("1.0x", 460, 500, 60, 30));
        }

        public void Scroll(int x, int y, int deltaX, int deltaY)
        {
            Actions.Add("scroll " + deltaX + "," + deltaY);
            _scrollCount++;
        }

        public void Drag(int fromX, int fromY, int toX, int toY) =>
            Actions.Add("drag " + fromX + "," + fromY + "->" + toX + "," + toY);

        public void Hover(int x, int y, int holdMs) =>
            Actions.Add("hover " + x + "," + y + " " + holdMs);

        // Synthetic slider: track x 200..600 at y 500, handle starts x 300.
        public bool HasSlider = true;
        public int UnstableFrames;   // >0: slider drawn 30px lower (panel animating)
        public int HandleX = 300;
        public int SecondHandleX = -1;   // >=0 draws a second slider at y 650

        public void DragSlow(int fromX, int fromY, int toX, int toY)
        {
            Actions.Add("dragslow " + fromX + "," + fromY + "->" + toX + "," + toY);
            if (Math.Abs(fromY - 500) <= 6 && Math.Abs(fromX - HandleX) <= 8)
                HandleX = Math.Clamp(toX, 200, 600);
        }

        public PixelFrame CaptureFrame()
        {
            const int w = 1000, h = 800;
            var bytes = new byte[w * h * 4];
            void Fill(int x0, int y0, int x1, int y1, byte r, byte g, byte b)
            {
                for (int y = Math.Max(0, y0); y <= Math.Min(h - 1, y1); y++)
                    for (int x = Math.Max(0, x0); x <= Math.Min(w - 1, x1); x++)
                    {
                        int o = (y * w + x) * 4;
                        bytes[o] = b; bytes[o + 1] = g; bytes[o + 2] = r; bytes[o + 3] = 255;
                    }
            }
            Fill(0, 0, w - 1, h - 1, 24, 24, 28);                 // dark menu
            if (FallbackTrack && (!PanelToggle || PanelOpen))
            {
                // White/grey track line left of the 1.0x label at (400,500),
                // no handle blob: detection must fail, line evidence passes.
                Fill(288, 498 + FallbackTrackDy, 340, 501 + FallbackTrackDy, 245, 245, 245);
                Fill(340, 498 + FallbackTrackDy, 378, 501 + FallbackTrackDy, 110, 110, 110);
            }
            bool transient = AmbiguousFrames >= 0;
            bool ambNow = AmbiguousFrames > 0;
            if (ambNow) AmbiguousFrames--;
            if (HasSlider && (!transient || ambNow))
            {
                int dy = UnstableFrames > 0 ? 30 : 0;
                if (UnstableFrames > 0) UnstableFrames--;
                Fill(200, 498 + dy, HandleX, 502 + dy, 220, 40, 40);
                Fill(HandleX, 498 + dy, 600, 502 + dy, 110, 110, 110);
                Fill(HandleX - 9, 491 + dy, HandleX + 9, 509 + dy, 245, 245, 245);
            }
            if (SecondHandleX >= 0 && (!transient || ambNow))
            {
                Fill(200, 648, SecondHandleX, 652, 220, 40, 40);
                Fill(SecondHandleX, 648, 600, 652, 110, 110, 110);
                Fill(SecondHandleX - 9, 641, SecondHandleX + 9, 659, 245, 245, 245);
            }
            return new PixelFrame(bytes, w, h, 0, 0);
        }

        public void TypeText(string text)
        {
            Actions.Add("type");
            Typed += text;
        }

        public void Key(string key) => Actions.Add("key " + key);
        public void Home() => Actions.Add("home");
        public void Back() => Actions.Add("back");

        public bool OpenApp(string name, out string opened, out string error)
        {
            Actions.Add("open " + name);
            opened = name;
            error = "";
            ForegroundWindow = Win(name, name.ToLowerInvariant());
            return true;
        }

        public ScreenshotResult Screenshot(double quality) =>
            new(new byte[] { 0xFF, 0xD8, 0xFF }, 1920, 1080, 1600, 900, 1600.0 / 1920);
    }

    private static void ExecutorBatch()
    {
        var desktop = new FakeDesktop();
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run(
            "ADVPILOT 1; OPEN 메모장 | Notepad; TAP 파일; SEE 편집; TYPE 안녕; ENTER; SEE 파일; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""), "batch verified");
        True(report["steps"] is JsonArray steps && steps.Count == 6, "six steps reported");
        JsonObject first = (JsonObject)((JsonArray)report["steps"]!)[0]!;
        True(first["ms"] != null, "per-step ms present");
        True(desktop.Actions.Contains("type"), "typed in batch");
    }

    private static void ExecutorMissingLabel()
    {
        var desktop = new FakeDesktop();
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run("ADVPILOT 1; TAP 없는라벨; SEE 파일; END");
        Eq("not_verified", JsonUtil.Str(report, "outcome", ""), "missing label outcome");
        Eq("labelNotFound", JsonUtil.Str(report, "reason", ""), "missing label reason");
        True(!desktop.Actions.Any(a => a.StartsWith("click")), "nothing clicked on guess");
    }

    private static void ExecutorAmbiguous()
    {
        var desktop = new FakeDesktop();
        desktop.Items.Add(new TextItem("파일", 900, 800, 60, 24, Clickable: true));
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run("ADVPILOT 1; TAP 파일; SEE 편집; END");
        Eq("ambiguousLabel", JsonUtil.Str(report, "reason", ""), "ambiguous stops");
        True(!desktop.Actions.Any(a => a.StartsWith("click")), "ambiguous clicks nothing");
    }

    private static void ExecutorConfirm()
    {
        var desktop = new FakeDesktop();
        desktop.Items.Add(new TextItem("결제하기", 500, 600, 120, 40, Clickable: true));
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run("ADVPILOT 1; TAP 결제하기; SEE 파일; END");
        Eq("confirmRequired", JsonUtil.Str(report, "reason", ""), "confirm stops plan");
        True(!desktop.Actions.Any(a => a.StartsWith("click")), "confirm clicks nothing");
        True(PlanExecutor.FailureText(report)!.Contains("confirmRequired"),
            "failure text explains");
    }

    private static void ExecutorPolicy()
    {
        var desktop = new FakeDesktop { ForegroundWindow = Win("KB국민은행", "chrome") };
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run("ADVPILOT 1; TAP 파일; SEE 편집; END");
        True(JsonUtil.Str(report, "reason", "").StartsWith("app_policy_blocked"),
            "finance window blocks plan step");
        JsonObject home = executor.Run("ADVPILOT 1; HOME; WAIT 0.2; END");
        True(JsonUtil.Str(home, "reason", "") != "app_policy_blocked:chrome",
            "HOME escapes blocked window");
    }

    private static void ExecutorScrollUntil()
    {
        var desktop = new FakeDesktop { ScrollsUntilReveal = 2, RevealLabel = "개인 설정" };
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run(
            "ADVPILOT 1; SCROLL UNTIL 개인 설정; TAP 개인 설정; SEE 파일; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""), "scroll until verified");
    }

    private static void ExecutorSeeDrift()
    {
        var desktop = new FakeDesktop { DriftTo = Win("다른 창", "other") };
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run("ADVPILOT 1; SEE 없는본문; END");
        Eq("notSeenForegroundChanged", JsonUtil.Str(report, "reason", ""),
            "drift cause in reason");
        JsonObject step = (JsonObject)((JsonArray)report["steps"]!)[0]!;
        Eq("다른 창", JsonUtil.Str(step, "foreground_title", ""),
            "drift foreground reported");
        True(step["see_captures"] != null, "capture count reported");
    }

    private static void ExecutorNotArmed()
    {
        var desktop = new FakeDesktop();
        var executor = new PlanExecutor(desktop, new FakeState { Armed = false });
        JsonObject report = executor.Run("ADVPILOT 1; TAP 파일; END");
        Eq("blocked", JsonUtil.Str(report, "outcome", ""), "disarmed blocked");
        Eq(0, desktop.Actions.Count, "disarmed does nothing");
    }

    // ------------------------------------------------------------------ handler

    private static (CommandHandler, FakeDesktop) Handler()
    {
        var desktop = new FakeDesktop();
        return (new CommandHandler(desktop, new FakeState()), desktop);
    }

    private static JsonObject Payload(JsonObject result) => (JsonObject)result["payload"]!;

    private static void HandlerTap()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        JsonObject result = handler.Handle("phone.tap",
            new JsonObject { ["label"] = "파일" });
        Eq(true, result["ok"]!.GetValue<bool>(), "tap ok");
        True(desktop.Actions.Contains("click left 40,20"), "clicked label centre");
        JsonObject payload = Payload(result);
        True(payload["texts"] is JsonArray, "brief texts returned with action");
        True(payload["windows"] is JsonArray, "window list returned");
        True(payload["elapsed_ms"] != null, "elapsed_ms returned");
        True(payload["timings"] is JsonObject, "timings returned");
    }

    private static void HandlerType()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        JsonObject result = handler.Handle("phone.type", new JsonObject
        {
            ["text"] = "안녕하세요",
            ["label"] = "본문 입력",
            ["enter"] = true,
        });
        Eq(true, result["ok"]!.GetValue<bool>(), "type ok");
        Eq("안녕하세요", desktop.Typed, "Korean typed");
        True(desktop.Actions.Contains("key enter"), "enter sent in same call");
        Eq(true, Payload(result)["committed"]!.GetValue<bool>(), "committed read-back");
    }

    private static void HandlerInputs()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        handler.Handle("phone.tap", new JsonObject
        {
            ["x"] = 10, ["y"] = 10, ["button"] = "right",
        });
        handler.Handle("phone.key", new JsonObject { ["key"] = "ctrl+s" });
        handler.Handle("phone.swipe", new JsonObject
        {
            ["from_x"] = 0, ["from_y"] = 0, ["to_x"] = 100, ["to_y"] = 50,
        });
        handler.Handle("phone.swipe", new JsonObject { ["direction"] = "down" });
        True(desktop.Actions.Contains("click right 10,10"), "right click");
        True(desktop.Actions.Contains("key ctrl+s"), "key combo");
        True(desktop.Actions.Any(a => a.StartsWith("drag")), "drag");
        True(desktop.Actions.Any(a => a.StartsWith("scroll")), "wheel scroll");
    }

    private static void HandlerPolicy()
    {
        var desktop = new FakeDesktop { ForegroundWindow = Win("신한은행 SOL", "chrome") };
        var handler = new CommandHandler(desktop, new FakeState());
        JsonObject screen = handler.Handle("phone.screen",
            new JsonObject { ["include_image"] = false, ["upload"] = false });
        Eq(false, screen["ok"]!.GetValue<bool>(), "screen refused in finance window");
        True(JsonUtil.Str(screen, "error", "").Contains("app_policy_blocked"),
            "refusal code present");
        Eq(0, ((JsonArray)Payload(screen)["texts"]!).Count, "no texts leaked");
        JsonObject tap = handler.Handle("phone.tap", new JsonObject { ["x"] = 1, ["y"] = 1 });
        Eq(false, tap["ok"]!.GetValue<bool>(), "tap refused");
        JsonObject home = handler.Handle("phone.home", new JsonObject());
        Eq(true, home["ok"]!.GetValue<bool>(), "home escapes");
    }

    private static void HandlerOpenThen()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        JsonObject result = handler.Handle("phone.open", new JsonObject
        {
            ["name"] = "메모장",
            ["then"] = "파일",
            ["then_see"] = "편집",
        });
        Eq(true, result["ok"]!.GetValue<bool>(), "open+then ok");
        Eq("verified", JsonUtil.Str(Payload(result), "outcome", ""), "mini plan verified");
        True(desktop.Actions.Contains("open 메모장"), "opened");
        True(desktop.Actions.Contains("click left 40,20"), "then clicked");
    }

    private static void HandlerHealthGuide()
    {
        var desktop = new FakeDesktop();
        var handler = new CommandHandler(desktop,
            new FakeState { Armed = false });
        JsonObject health = handler.Handle("device.health", new JsonObject());
        Eq(true, health["ok"]!.GetValue<bool>(), "health answers disarmed");
        Eq(false, Payload(health)["armed"]!.GetValue<bool>(), "armed reported");
        JsonObject guide = handler.Handle("device.guide", new JsonObject());
        True(JsonUtil.Str(Payload(guide), "guide", "").Contains("phone.run"),
            "guide returned");
    }

    private static void HandlerBlockedSnapshot()
    {
        var desktop = new FakeDesktop
        {
            ForegroundWindow = Win("KB국민은행 계좌 123-456", "chrome"),
        };
        desktop.Items = new List<TextItem>
        {
            new("잔액 1,000,000원", 400, 300, 300, 40),
        };
        var handler = new CommandHandler(desktop, new FakeState());
        JsonObject result = handler.Handle("phone.run",
            new JsonObject { ["plan"] = "ADVPILOT 1; HOME; WAIT 0.1; END" });
        var payload = (JsonObject)result["payload"]!;
        Eq(0, ((JsonArray)payload["texts"]!).Count,
            "blocked window texts never serialized");
        Eq("(blocked)",
            JsonUtil.Str((JsonObject)payload["foreground"]!, "title", ""),
            "blocked window title redacted");
        True(!payload.ToJsonString().Contains("잔액"),
            "no blocked text anywhere in payload");
    }

    private static void ExecutorDisarmBeforeClick()
    {
        var state = new FakeState();
        var desktop = new FakeDesktop();
        desktop.OnCapture = () => state.Armed = false;
        var executor = new PlanExecutor(desktop, state);
        JsonObject report = executor.Run("ADVPILOT 1; TAP 파일; SEE 편집; END");
        Eq("cancelled", JsonUtil.Str(report, "reason", ""),
            "disarm during search cancels");
        True(!desktop.Actions.Any(a => a.StartsWith("click")),
            "no click after disarm");
    }

    // ------------------------------------------------------------------ hover/slider

    private static void SliderFind()
    {
        var desktop = new FakeDesktop();
        SliderFinder.Result r = SliderFinder.Find(desktop.CaptureFrame());
        True(r.Best != null, "slider found");
        Eq(200, r.Best!.TrackStart, "track start");
        Eq(600, r.Best.TrackEnd, "track end");
        Eq(500, r.Best.TrackCross, "track row");
        True(Math.Abs(r.Best.HandleX - 300) <= 2, "handle at 300, got " + r.Best.HandleX);
        True(Math.Abs(r.Best.Fraction - 0.25) < 0.02, "fraction 0.25");
        // Progress bar: same track, no handle blob -> rejected, no guessing.
        desktop.HasSlider = false;
        Eq(null, SliderFinder.Find(desktop.CaptureFrame()).Best, "bare frame: none");
    }

    private static void SliderAmbiguous()
    {
        var desktop = new FakeDesktop { SecondHandleX = 400 };
        SliderFinder.Result r = SliderFinder.Find(desktop.CaptureFrame());
        True(r.Ambiguous && r.Best == null, "two alike sliders ambiguous");
        SliderFinder.Result narrowed = SliderFinder.Find(
            desktop.CaptureFrame(), (100, 430, 700, 140));
        True(narrowed.Best != null && narrowed.Best.TrackCross == 500,
            "region narrows to the first slider");
    }

    private static void HandlerHover()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        JsonObject result = handler.Handle("phone.tap", new JsonObject
        {
            ["label"] = "파일", ["hover"] = true, ["hover_ms"] = 900,
        });
        Eq(true, result["ok"]!.GetValue<bool>(), "hover ok");
        True(desktop.Actions.Contains("hover 40,20 900"), "hovered label centre");
        True(!desktop.Actions.Any(a => a.StartsWith("click")), "hover never clicks");
    }

    private static void HandlerSlider()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        JsonObject result = handler.Handle("phone.swipe", new JsonObject
        {
            ["slider"] = true, ["fraction"] = 1.0,
        });
        Eq(true, result["ok"]!.GetValue<bool>(),
            "slider ok: " + result.ToJsonString());
        Eq(600, desktop.HandleX, "handle dragged to right end");
        JsonObject payload = Payload(result);
        Eq(true, payload["slider_verified"]!.GetValue<bool>(), "handle verified");
        True(desktop.Actions.Any(a => a.StartsWith("hover 300,500")),
            "hovered the handle before pressing");
        True(desktop.Actions.Any(a => a.StartsWith("dragslow 300,500->600,500")),
            "dragged along the track line");
        True(!desktop.Actions.Any(a => a.StartsWith("click")),
            "no click that could pause playback");
    }

    private static void HandlerSliderMissing()
    {
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        desktop.HasSlider = false;
        JsonObject result = handler.Handle("phone.swipe", new JsonObject
        {
            ["slider"] = true, ["fraction"] = 1.0,
        });
        Eq(false, result["ok"]!.GetValue<bool>(), "missing slider refused");
        True(JsonUtil.Str(result, "error", "").Contains("sliderNotFound"),
            "reason reported");
        Eq(0, desktop.Actions.Count, "nothing pressed on a guess");
    }

    private static void ExecutorHoverSlide()
    {
        var desktop = new FakeDesktop();
        desktop.Items.Add(new TextItem("재생 속도", 300, 460, 120, 30, Clickable: true));
        desktop.Items.Add(new TextItem("1.5x", 700, 460, 60, 30));
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run(
            "ADVPILOT 1; HOVER 재생 속도; SLIDE 1 NEAR 재생 속도; SEE 1.5x; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""),
            "hover+slide plan verified: " + report.ToJsonString());
        Eq(600, desktop.HandleX, "handle at right end");
        // Parser/render round trip for the new verbs.
        PilotPlan plan = PilotPlan.Parse(
            "ADVPILOT 1; HOVER 설정 | Settings; SLIDE 0.75; END");
        PilotPlan again = PilotPlan.Parse(PilotPlan.Render(plan));
        Eq(0.75, again.Steps[1].Fraction, "slide fraction round trip");
        ExpectPlanError("ADVPILOT 1; SLIDE 2; END", PilotPlan.Reason.BadNumber);
        ExpectPlanError("ADVPILOT 1; HOVER; END", PilotPlan.Reason.MissingArgument);
    }

    private static void SliderSeekBarClipped()
    {
        // Netflix-like frame: a seek bar spanning the whole width (clipped
        // by the search box, thumb showing) plus the small speed slider in
        // the panel above the 1.0x button at (800,700). The old region
        // (70px up, rightward) missed the panel; the seek bar must not win.
        const int w = 1200, h = 800;
        var bytes = new byte[w * h * 4];
        void Fill(int x0, int y0, int x1, int y1, byte r, byte g, byte b)
        {
            for (int y = Math.Max(0, y0); y <= Math.Min(h - 1, y1); y++)
                for (int x = Math.Max(0, x0); x <= Math.Min(w - 1, x1); x++)
                {
                    int o = (y * w + x) * 4;
                    bytes[o] = b; bytes[o + 1] = g; bytes[o + 2] = r; bytes[o + 3] = 255;
                }
        }
        Fill(0, 0, w - 1, h - 1, 18, 18, 20);                    // video
        Fill(40, 618, 500, 622, 229, 9, 20);                     // seek filled
        Fill(500, 618, 1160, 622, 110, 110, 110);                // seek rest
        Fill(491, 611, 509, 629, 245, 245, 245);                 // seek thumb
        Fill(420, 698, 580, 702, 220, 40, 40);                   // speed filled, left of label
        Fill(580, 698, 740, 702, 110, 110, 110);                 // speed rest
        Fill(571, 691, 589, 709, 245, 245, 245);                 // speed handle
        var frame = new PixelFrame(bytes, w, h, 0, 0);
        SliderFinder.Result r = SliderFinder.Find(
            frame, SliderControl.RegionNear(800, 700), (800, 700));
        True(r.Best != null, "panel slider found, not ambiguous: " + r.Candidates);
        Eq(700, r.Best!.TrackCross, "speed slider row, not seek bar");
        True(Math.Abs(r.Best.HandleX - 580) <= 2, "speed handle x");
    }

    private static void HandlerSliderRetry()
    {
        // Panel still animating: first frame's track is 30px off, so the
        // pre-press frame disagrees. v0.1.13 stopped as sliderMoved with
        // nothing pressed; now it re-searches until stable, then drags.
        (CommandHandler handler, FakeDesktop desktop) = Handler();
        desktop.UnstableFrames = 1;
        JsonObject result = handler.Handle("phone.swipe", new JsonObject
        {
            ["slider"] = true, ["fraction"] = 1.0,
            ["near_x"] = 400, ["near_y"] = 560,
        });
        Eq(true, result["ok"]!.GetValue<bool>(),
            "retry slider ok: " + result.ToJsonString());
        Eq(600, desktop.HandleX, "handle dragged after stabilising");
        JsonObject payload = Payload(result);
        True(payload["slider_attempts"]!.GetValue<int>() >= 2,
            "attempts reported");
    }

    private static void ExecutorTapSlideExpect()
    {
        var desktop = new FakeDesktop();
        desktop.Items.Add(new TextItem("1.0x", 300, 460, 60, 30, Clickable: true));
        desktop.Items.Add(new TextItem("1.5x", 700, 460, 60, 30));
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run(
            "ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x EXPECT 1.5x; SEE 1.5x; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""),
            "tap+slide+expect verified: " + report.ToJsonString());
        Eq(600, desktop.HandleX, "handle at right end");
        PilotPlan plan = PilotPlan.Parse(
            "ADVPILOT 1; SLIDE 1 NEAR 1.0x EXPECT 1.5x; END");
        PilotPlan again = PilotPlan.Parse(PilotPlan.Render(plan));
        Eq("1.5x", again.Steps[0].ExpectLabels![0], "expect round trip");
        Eq("1.0x", again.Steps[0].Labels[0], "near round trip");
    }

    private static void SliderNetflixWhite()
    {
        // Real-device geometry, 3840x2160: label 1.0x centre (3324,2090),
        // track 3045..3270 on the same row, filled WHITE, handle WHITE
        // circle (white-on-white), unfilled translucent grey over a dark
        // gradient with bright video patches; seek bar above with thumb.
        const int w = 3840, h = 2160;
        var bytes = new byte[w * h * 4];
        void Fill(int x0, int y0, int x1, int y1, byte r, byte g, byte b)
        {
            for (int y = Math.Max(0, y0); y <= Math.Min(h - 1, y1); y++)
                for (int x = Math.Max(0, x0); x <= Math.Min(w - 1, x1); x++)
                {
                    int o = (y * w + x) * 4;
                    bytes[o] = b; bytes[o + 1] = g; bytes[o + 2] = r; bytes[o + 3] = 255;
                }
        }
        for (int y = 0; y < h; y++)
        {
            byte v = (byte)(y > 1900 ? 14 : 30 + (y * 37 % 50));
            Fill(0, y, w - 1, y, v, v, (byte)(v + 4));
        }
        Fill(2900, 2020, 3100, 2060, 230, 220, 200);   // bright video patch
        Fill(120, 1996, 1900, 2000, 229, 9, 20);       // seek filled
        Fill(1900, 1996, 3720, 2000, 110, 110, 110);   // seek rest
        Fill(1890, 1987, 1910, 2009, 245, 245, 245);   // seek thumb
        void DrawTrack(bool handle)
        {
            Fill(3045, 2088, 3120, 2091, 245, 245, 245);   // filled white
            Fill(3120, 2088, 3270, 2091, 105, 105, 108);   // unfilled grey
            if (handle)
                for (int y = 2079; y <= 2101; y++)
                    for (int x = 3109; x <= 3131; x++)
                        if ((x - 3120) * (x - 3120) + (y - 2090) * (y - 2090) <= 121)
                            Fill(x, y, x, y, 245, 245, 245);
        }
        DrawTrack(handle: true);
        var frame = new PixelFrame(bytes, w, h, 0, 0);
        SliderFinder.Result r = SliderFinder.Find(
            frame, SliderControl.RegionNear(3324, 2090), (3324, 2090));
        True(r.Best != null, "white-on-white slider found, candidates=" + r.Candidates);
        True(Math.Abs(r.Best!.TrackCross - 2090) <= 2, "track row ~ label row, got " + r.Best.TrackCross);
        True(Math.Abs(r.Best.HandleX - 3120) <= 4,
            "handle x ~3120, got " + r.Best.HandleX);
        True(r.Best.TrackStart <= 3055 && r.Best.TrackEnd >= 3260,
            "track span " + r.Best.TrackStart + ".." + r.Best.TrackEnd);
        // Same track without the handle circle is a progress bar: refuse.
        DrawTrack(handle: false);
        Fill(3109, 2079, 3131, 2087, 14, 14, 18);
        Fill(3109, 2092, 3131, 2101, 14, 14, 18);
        Eq(null, SliderFinder.Find(frame, SliderControl.RegionNear(3324, 2090),
            (3324, 2090)).Best, "handle-less white track rejected");
    }

    private static void ExecutorSlideFallback()
    {
        // Detection finds no handle (track line only); after retries the
        // estimated track point is clicked once and EXPECT verifies.
        var desktop = new FakeDesktop { HasSlider = false, FallbackTrack = true };
        desktop.Items.Add(new TextItem("1.0x", 400, 500, 60, 30, Clickable: true));
        var executor = new PlanExecutor(desktop, new FakeState());
        JsonObject report = executor.Run(
            "ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x EXPECT 1.5x; SEE 1.5x; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""),
            "fallback plan verified: " + report.ToJsonString());
        True(desktop.Actions.Any(a => a.StartsWith("click left 348,500")),
            "clicked estimated track point: " + string.Join(";", desktop.Actions));
        // No EXPECT label -> no fallback click at all (unverifiable guess).
        var desktop2 = new FakeDesktop { HasSlider = false, FallbackTrack = true };
        desktop2.Items.Add(new TextItem("1.0x", 400, 500, 60, 30, Clickable: true));
        JsonObject report2 = new PlanExecutor(desktop2, new FakeState()).Run(
            "ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x; END");
        True(JsonUtil.Str(report2, "outcome", "") != "verified",
            "no EXPECT, no fallback");
        True(!desktop2.Actions.Any(a => a.StartsWith("click left 348")),
            "nothing clicked without EXPECT");
    }

    private static void ExecutorSlidePanelToggle()
    {
        // Real-device v0.1.16: down-slide ok, then TAP 1.0x while the
        // panel was still open toggled it shut, up-slide sliderNotFound.
        // SLIDE must click the anchor to reopen and then verify EXPECT.
        var desktop = new FakeDesktop
        {
            HasSlider = false, FallbackTrack = true,
            PanelToggle = true, PanelOpen = true,
        };
        desktop.Items.Add(new TextItem("1.0x", 400, 500, 60, 30, Clickable: true));
        JsonObject report = new PlanExecutor(desktop, new FakeState()).Run(
            "ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x EXPECT 1.5x; SEE 1.5x; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""),
            "panel toggle reopen verified: " + report.ToJsonString());
        True(desktop.Actions.Any(a => a.StartsWith("click left 348,500")),
            "clicked track after reopen: " + string.Join(";", desktop.Actions));
    }

    private static void ExecutorSlideFallbackTransient()
    {
        // Real-device v0.1.15 failure: 1.5x, SLIDE 0.33 EXPECT 1.0x ended
        // sliderNotFound and the track-click fallback was never reached.
        // A transient ambiguous frame must not veto the fallback once
        // detection has been continuously not-found; EXPECT speed (1.0x),
        // not fraction, sets the click target (318 at this scale).
        var desktop = new FakeDesktop
        {
            FallbackTrack = true, FallbackTrackDy = 75,
            SecondHandleX = 400, AmbiguousFrames = 3,
        };
        desktop.Items.Add(new TextItem("1.5x", 400, 575, 60, 30, Clickable: true));
        JsonObject report = new PlanExecutor(desktop, new FakeState()).Run(
            "ADVPILOT 1; TAP 1.5x; SLIDE 0.33 NEAR 1.5x EXPECT 1.0x; SEE 1.0x; END");
        Eq("verified", JsonUtil.Str(report, "outcome", ""),
            "fallback after transient ambiguity: " + report.ToJsonString());
        True(desktop.Actions.Any(a => a.StartsWith("click left 318,575")),
            "clicked 1.0x estimated point: " + string.Join(";", desktop.Actions));
        // Anchor a few px off the track centre: row probe still clicks.
        var desktop2 = new FakeDesktop
        {
            HasSlider = false, FallbackTrack = true, FallbackTrackDy = 6,
        };
        desktop2.Items.Add(new TextItem("1.0x", 400, 500, 60, 30, Clickable: true));
        JsonObject report2 = new PlanExecutor(desktop2, new FakeState()).Run(
            "ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x EXPECT 1.5x; SEE 1.5x; END");
        Eq("verified", JsonUtil.Str(report2, "outcome", ""),
            "fallback row probe: " + report2.ToJsonString());
        True(desktop2.Actions.Any(a => a.StartsWith("click left 348,504")),
            "clicked probed track row: " + string.Join(";", desktop2.Actions));
        // No track line at all: fallback reached, guard refuses, and the
        // result detail carries the line-evidence diagnostic.
        var desktop3 = new FakeDesktop { HasSlider = false };
        desktop3.Items.Add(new TextItem("1.0x", 400, 500, 60, 30, Clickable: true));
        JsonObject report3 = new PlanExecutor(desktop3, new FakeState()).Run(
            "ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x EXPECT 1.5x; END");
        True(JsonUtil.Str(report3, "outcome", "") != "verified",
            "no line, no fallback click");
        True(report3.ToJsonString().Contains("fallback line evidence"),
            "diagnostic in detail: " + report3.ToJsonString());
        True(!desktop3.Actions.Any(a => a.StartsWith("click left 348")),
            "nothing clicked without line evidence");
    }
}
