using System.Text;
using MusePair.Core;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Security.Cryptography;
using Windows.Storage.Streams;

// WinRT GATT 서버 전송. Android판 ble/BlePairingServer.java와 같은 모양이다:
// RX는 write + writeWithoutResponse, TX는 read + notify(CCCD는 시스템이 자동
// 생성), 응답 청크는 50ms 간격, JSON만 0xFE 프레이밍하고 맨 상태 문자열은
// 그대로, auth_ok 뒤 1.2초 있다가 광고를 멈춘다. 프로토콜 판단은 전부
// MusePair.Core의 PairingSession이 한다.
//
// Windows 제약, 정직하게: 광고 로컬 이름은 앱이 못 바꾼다.
// GattServiceProviderAdvertisingParameters에는 IsConnectable/IsDiscoverable
// 뿐이고, IsDiscoverable면 PC의 친숙한 이름이, 둘 다 켜면 서비스 UUID가
// 광고에 실린다 (Microsoft GATT 서버 문서). 원본(Mac/iOS)이 확인한 것은
// Muse 앱이 서비스 UUID를 요구한다는 것까지이고, MG- 이름 없이 목록에
// 뜨는지는 실기기 미검증이다.

internal sealed class BleServer
{
    private static readonly TimeSpan ChunkStagger = TimeSpan.FromMilliseconds(50);

    private readonly PairingSession _session;
    private readonly string _outPath;
    private readonly BleFraming.Assembler _assembler = new();
    private readonly Queue<byte[]> _txQueue = new();
    private readonly object _txLock = new();
    // PairingSession은 스레드 안전하지 않다. WinRT 이벤트는 임의 스레드로
    // 오므로 세션·어셈블러 접근은 전부 이 게이트 안에서 직렬화한다.
    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly SemaphoreSlim _txGate = new(1, 1);
    private readonly TaskCompletionSource<int> _done =
        new(TaskCreationOptions.RunContinuationsAsynchronously);

    private GattServiceProvider? _provider;
    private GattLocalCharacteristic? _tx;
    private string? _centralId;      // 첫 폰만 받는다 (원본의 first subscriber)
    private byte[] _lastTx = Array.Empty<byte>();
    private bool _verifying;
    private volatile bool _finished;
    // 광고 상태: 실기기에서 시작 직후 Aborted가 먼저 오고 곧이어 Started가
    // 오는 것이 확인됐다 (2026-12-21, MG-WIN). Aborted 하나로 종료하면
    // Started가 와도 프로그램이 이미 끝나 광고가 꺼진다. 상태만 찍고,
    // 잠시 안에 Started가 안 오면 제한 횟수만 다시 시작한다.
    private readonly object _adLock = new();
    private bool _adStarted;
    private bool _adRetryRunning;
    private bool _sawWrite;

    public BleServer(PairingSession session, string outPath)
    {
        _session = session;
        _outPath = outPath;
    }

    public async Task<int> RunAsync(TimeSpan timeout, CancellationToken cancel)
    {
        Console.WriteLine("[3/4] GATT 서비스를 만듭니다…");
        GattServiceProviderResult result =
            await GattServiceProvider.CreateAsync(Guid.Parse(BleConstants.ServiceUuid));
        if (result.Error != BluetoothError.Success)
        {
            Console.Error.WriteLine($"GATT 서비스를 만들지 못했습니다 (BluetoothError = {result.Error}).");
            Console.Error.WriteLine("RadioNotAvailable면 블루투스가 꺼졌거나 비행기 모드, DisabledByPolicy면");
            Console.Error.WriteLine("정책 차단, NotSupported면 주변기기 역할 미지원입니다.");
            return 1;
        }
        Console.WriteLine("[3/4] GATT 서비스 생성 완료.");
        _provider = result.ServiceProvider;
        _provider.AdvertisementStatusChanged += OnAdvertisementStatusChanged;

        var rxParams = new GattLocalCharacteristicParameters
        {
            CharacteristicProperties =
                GattCharacteristicProperties.Write | GattCharacteristicProperties.WriteWithoutResponse,
            WriteProtectionLevel = GattProtectionLevel.Plain,
        };
        GattLocalCharacteristicResult rxResult = await _provider.Service
            .CreateCharacteristicAsync(Guid.Parse(BleConstants.RxUuid), rxParams);
        if (rxResult.Error != BluetoothError.Success)
        {
            Console.Error.WriteLine($"RX 특성을 만들지 못했습니다 (BluetoothError = {rxResult.Error}).");
            return 1;
        }
        rxResult.Characteristic.WriteRequested += OnWriteRequested;
        Console.WriteLine("[3/4] RX 특성 완료.");

        var txParams = new GattLocalCharacteristicParameters
        {
            CharacteristicProperties =
                GattCharacteristicProperties.Read | GattCharacteristicProperties.Notify,
            ReadProtectionLevel = GattProtectionLevel.Plain,
        };
        GattLocalCharacteristicResult txResult = await _provider.Service
            .CreateCharacteristicAsync(Guid.Parse(BleConstants.TxUuid), txParams);
        if (txResult.Error != BluetoothError.Success)
        {
            Console.Error.WriteLine($"TX 특성을 만들지 못했습니다 (BluetoothError = {txResult.Error}).");
            return 1;
        }
        _tx = txResult.Characteristic;
        _tx.ReadRequested += OnReadRequested;
        _tx.SubscribedClientsChanged += OnSubscribedClientsChanged;
        Console.WriteLine("[3/4] TX 특성 완료. 광고를 시작합니다…");

        StartAdvertising();

        Console.WriteLine();
        Console.WriteLine("[4/4] 광고 시작 완료. 폰의 Muse 앱에서:");
        Console.WriteLine("  1. 커뮤니티 기기를 허용합니다.");
        Console.WriteLine($"  2. 목록에서 이 PC({Environment.MachineName})를 고릅니다.");
        Console.WriteLine("  3. \"Use current connection\"을 누릅니다.");
        Console.WriteLine($"최대 {timeout.TotalMinutes:0}분 기다립니다. Ctrl+C로 취소할 수 있습니다.");
        Console.WriteLine("목록에 안 뜨면: 양쪽 블루투스 껐다 켜기, 폰 설정에서 이 PC의 옛 등록");
        Console.WriteLine("지우기, 그래도 안 되면 README의 폴백(PC 이름 MG-win 임시 변경 등)을 보세요.");
        Console.WriteLine();

        using var timeoutCts = new CancellationTokenSource(timeout);
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(cancel, timeoutCts.Token);
        using var reg = linked.Token.Register(() =>
            _done.TrySetResult(cancel.IsCancellationRequested ? 130 : 3));
        int code = await _done.Task;
        if (code == 3)
            Console.Error.WriteLine($"시간이 다 됐습니다 ({timeout.TotalMinutes:0}분). 폰이 연결하지 않았습니다.");
        else if (code == 130)
            Console.WriteLine("취소했습니다.");
        return code;
    }

    public void Stop()
    {
        try { _provider?.StopAdvertising(); } catch { /* 이미 멈춤 */ }
        _provider = null;
    }

    // ------------------------------------------------------------ WinRT 이벤트

    private void StartAdvertising()
    {
        _provider?.StartAdvertising(new GattServiceProviderAdvertisingParameters
        {
            IsConnectable = true,
            IsDiscoverable = true,
        });
    }

    private void OnAdvertisementStatusChanged(
        GattServiceProvider sender, GattServiceProviderAdvertisementStatusChangedEventArgs args)
    {
        Console.WriteLine($"광고 상태: {args.Status} (BluetoothError = {args.Error})");
        if (args.Status is GattServiceProviderAdvertisementStatus.Started
            or GattServiceProviderAdvertisementStatus.StartedWithoutAllAdvertisementData)
        {
            lock (_adLock) _adStarted = true;
            if (args.Status == GattServiceProviderAdvertisementStatus.StartedWithoutAllAdvertisementData)
            {
                Console.Error.WriteLine(
                    "광고는 시작됐지만 데이터가 일부 빠졌습니다. 서비스 UUID가 빠졌으면");
                Console.Error.WriteLine(
                    "Muse 앱 목록에 안 뜰 수 있습니다 (기기 간 공유 등 시스템 광고 경합 의심).");
            }
            return;
        }
        if (args.Status != GattServiceProviderAdvertisementStatus.Aborted) return;
        // 종료하지 않는다. 시작 직후 Aborted 뒤 Started가 오는 실기기 사례가
        // 있다. 3초 안에 Started가 안 오면 다시 시작한다.
        Console.WriteLine(
            "광고가 중단됐다고 왔지만 종료하지 않습니다. Started가 뒤따라오는지 보고,");
        Console.WriteLine("안 오면 자동으로 다시 시작합니다.");
        lock (_adLock)
        {
            _adStarted = false;
            if (_adRetryRunning) return;
            _adRetryRunning = true;
        }
        _ = RetryAdvertisingAsync(args.Error);
    }

    private async Task RetryAdvertisingAsync(BluetoothError lastError)
    {
        try
        {
            for (int attempt = 1; attempt <= 5; attempt++)
            {
                await Task.Delay(TimeSpan.FromSeconds(3));
                lock (_adLock) { if (_adStarted) return; }
                if (_finished || _done.Task.IsCompleted) return;
                Console.WriteLine(
                    $"광고 재시작 {attempt}/5 (직전 BluetoothError = {lastError})…");
                try { _provider?.StopAdvertising(); } catch { /* 이미 멈춤 */ }
                try
                {
                    StartAdvertising();
                }
                catch (Exception ex)
                {
                    Console.Error.WriteLine(
                        $"광고 재시작 실패: {ex.GetType().Name} (0x{ex.HResult:X8}) {ex.Message}");
                }
            }
            await Task.Delay(TimeSpan.FromSeconds(3));
            lock (_adLock) { if (_adStarted) return; }
            if (_finished || _done.Task.IsCompleted) return;
            Console.Error.WriteLine(
                $"광고를 5번 다시 시작해도 Started가 오지 않았습니다 (BluetoothError = {lastError}).");
            Console.Error.WriteLine(
                "블루투스가 꺼졌거나 다른 앱이 같은 서비스를 광고 중일 수 있습니다.");
            _done.TrySetResult(1);
        }
        finally
        {
            lock (_adLock) _adRetryRunning = false;
        }
    }

    private void OnSubscribedClientsChanged(GattLocalCharacteristic sender, object args)
    {
        int count = sender.SubscribedClients.Count;
        if (count > 0)
        {
            Console.WriteLine("폰이 연결돼 알림을 구독했습니다. 페어링을 진행 중입니다.");
            _ = DrainTxAsync();
        }
        else if (!_finished && !_verifying)
        {
            // 원본이 구독 해제에 하는 것과 같은 리셋: 반쯤 끝난 세션의 키를
            // 다음 연결로 넘기지 않는다.
            _ = ResetAsync();
        }
    }

    private async Task ResetAsync()
    {
        await _gate.WaitAsync();
        try
        {
            if (_finished || _verifying) return;
            _centralId = null;
            _sawWrite = false;
            _assembler.Reset();
            _session.Reset();
            lock (_txLock) _txQueue.Clear();
            Console.WriteLine("연결이 끊겼습니다. 폰에서 다시 선택해 주세요.");
        }
        finally { _gate.Release(); }
    }

    private async void OnWriteRequested(GattLocalCharacteristic sender, GattWriteRequestedEventArgs args)
    {
        var deferral = args.GetDeferral();
        byte[]? packet = null;
        try
        {
            GattWriteRequest? request = await args.GetRequestAsync();
            if (request == null) return;
            if (!IsCentral(args.Session))
            {
                if (request.Option == GattWriteOption.WriteWithResponse)
                    request.RespondWithProtocolError(0x03); // Write Not Permitted
                return;
            }
            packet = ToBytes(request.Value);
            // 긴 쓰기(prepared write)는 Windows가 모아 한 번에 주는 것으로
            // 알려져 있지만 실기기 미검증이다. Offset이 0이 아니면 조각을
            // 잘못 먹이는 대신 이유를 남기고 버린다. 정상 경로는 MTU 안의
            // 0xFE 청크라 Offset은 0이다.
            if (request.Offset != 0)
            {
                Console.Error.WriteLine(
                    $"예상 밖의 긴 쓰기 조각입니다 (Offset = {request.Offset}, {packet.Length}바이트). 버립니다.");
                packet = null;
            }
            if (request.Option == GattWriteOption.WriteWithResponse)
                request.Respond();
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"쓰기 요청 처리 실패: {ex.GetType().Name} (0x{ex.HResult:X8}) {ex.Message}");
        }
        finally { deferral.Complete(); }

        // 응답을 먼저 끝내고, 처리는 게이트 안에서 순서대로.
        if (packet is { Length: > 0 } && !_sawWrite)
        {
            _sawWrite = true;
            Console.WriteLine($"폰의 첫 쓰기를 받았습니다 ({packet.Length}바이트). 페어링 메시지 처리 중입니다.");
        }
        if (packet is { Length: > 0 })
            _ = ProcessPacketAsync(packet);
    }

    private async void OnReadRequested(GattLocalCharacteristic sender, GattReadRequestedEventArgs args)
    {
        var deferral = args.GetDeferral();
        try
        {
            GattReadRequest? request = await args.GetRequestAsync();
            if (request == null) return;
            if (!IsCentral(args.Session))
            {
                request.RespondWithProtocolError(0x02); // Read Not Permitted
                return;
            }
            byte[] value = _lastTx;
            if (request.Offset > (uint)value.Length)
            {
                request.RespondWithProtocolError(0x07); // Invalid Offset
                return;
            }
            int offset = (int)request.Offset;
            request.RespondWithValue(CryptographicBuffer.CreateFromByteArray(
                value.AsSpan(offset).ToArray()));
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"읽기 요청 처리 실패: {ex.GetType().Name} (0x{ex.HResult:X8}) {ex.Message}");
        }
        finally { deferral.Complete(); }
    }

    private bool IsCentral(GattSession session)
    {
        string id = session.DeviceId.Id;
        if (_centralId == null)
        {
            _centralId = id; // 첫 폰이 이긴다
            Console.WriteLine("폰 연결을 감지했습니다 (첫 GATT 요청).");
        }
        return _centralId == id;
    }

    private static byte[] ToBytes(IBuffer buffer)
    {
        var reader = DataReader.FromBuffer(buffer);
        var bytes = new byte[reader.UnconsumedBufferLength];
        reader.ReadBytes(bytes);
        return bytes;
    }

    // ------------------------------------------------------- 전송 <-> 세션

    private async Task ProcessPacketAsync(byte[] packet)
    {
        await _gate.WaitAsync();
        try
        {
            byte[]? message = _assembler.Feed(packet);
            if (message == null || _finished) return;
            Console.WriteLine($"페어링 메시지 수신 ({message.Length}바이트, 내용은 표시하지 않음).");
            await Task.Delay(20); // Android판과 같은 작은 양보
            await SendAllAsync(_session.HandleMessage(message));

            PairingRecord? record = _session.TakeProvisionedRecord();
            if (record == null || _verifying) return;
            _verifying = true;
            try
            {
                Console.WriteLine("자격증명을 받았습니다. 서버에서 검증 중입니다 (/fetch_vms)…");
                (bool authOk, string reason) = await PairingVerifier.VerifyAsync(record);
                string? saveError = null;
                if (authOk)
                {
                    try
                    {
                        await File.WriteAllTextAsync(
                            _outPath, record.ToJson(), new UTF8Encoding(false));
                    }
                    catch (Exception ex)
                    {
                        saveError = $"{ex.GetType().Name} (0x{ex.HResult:X8}) {ex.Message}";
                    }
                }
                bool saved = authOk && saveError == null;
                await SendAllAsync(_session.FinishProvision(authOk, saved));

                if (!authOk)
                {
                    Console.Error.WriteLine($"받은 자격증명을 서버에서 확인하지 못했습니다: {reason}");
                    Console.Error.WriteLine("광고는 계속합니다. 폰에서 다시 시도하거나 Ctrl+C로 끝내세요.");
                }
                else if (!saved)
                {
                    Console.Error.WriteLine($"검증은 됐지만 파일을 쓰지 못했습니다: {saveError}");
                    Console.Error.WriteLine($"경로: {_outPath}");
                    _finished = true;
                    _done.TrySetResult(1);
                }
                else
                {
                    _finished = true;
                    PrintSuccess(record);
                    // 원본과 같이 auth_ok가 닿을 시간을 주고 멈춘다.
                    await Task.Delay(1200);
                    _done.TrySetResult(0);
                }
            }
            finally { _verifying = false; }
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"메시지 처리 실패: {ex.GetType().Name} (0x{ex.HResult:X8}) {ex.Message}");
        }
        finally { _gate.Release(); }
    }

    private void PrintSuccess(PairingRecord record)
    {
        Console.WriteLine();
        Console.WriteLine($"연결됐습니다 (node {record.NodeId}).");
        Console.WriteLine($"페어링 JSON: {_outPath}");
        Console.WriteLine();
        Console.WriteLine("!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!");
        Console.WriteLine("!! 이 파일에는 Muse 자격증명(토큰)이 그대로 들어 있습니다.");
        Console.WriteLine("!! 가진 사람은 누구나 이 기기로 행세할 수 있습니다.");
        Console.WriteLine("!! 폰에 가져온 뒤에는 이 파일과 옮긴 사본을 전부 지우세요.");
        Console.WriteLine("!! 메일·메신저·클라우드로 옮겼다면 그쪽 사본도 지우세요.");
        Console.WriteLine("!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!");
        Console.WriteLine();
        Console.WriteLine("다음: 파일을 폰으로 옮겨 MuseDive → 페어링 열기 →");
        Console.WriteLine("파일에서 가져오기 (또는 JSON 붙여넣기). QR은 만들지 않습니다 —");
        Console.WriteLine("패키지 없이 QR 인코더를 자체 구현하는 것보다 파일이 정직합니다.");
    }

    private async Task SendAllAsync(List<byte[]> messages)
    {
        int mtu = CurrentMtu();
        lock (_txLock)
        {
            foreach (byte[] m in messages)
            {
                // 원본: JSON은 청크로, 맨 평문 상태는 그대로.
                if (m.Length == 0 || m[0] != (byte)'{')
                {
                    _txQueue.Enqueue(m);
                }
                else
                {
                    try
                    {
                        foreach (byte[] chunk in BleFraming.EncodeChunks(m, mtu))
                            _txQueue.Enqueue(chunk);
                    }
                    catch (Exception ex)
                    {
                        // 너무 큰 응답: 자르지 않고 버리되, 이유는 남긴다.
                        Console.Error.WriteLine($"응답을 청크로 만들지 못했습니다: {ex.Message}");
                    }
                }
            }
        }
        await DrainTxAsync();
    }

    /// <summary>
    /// ATT MTU. GattSession.MaxPduSize가 협상된 MTU이고, 없으면 구독 클라이언트의
    /// MaxNotificationSize(MTU-3)에서 되돌린다. 둘 다 없으면 기본 23으로 보수적으로.
    /// EncodeChunks가 어차피 160바이트로 상한을 건다.
    /// </summary>
    private int CurrentMtu()
    {
        try
        {
            GattSubscribedClient? client = _tx?.SubscribedClients.FirstOrDefault();
            if (client == null) return 23;
            int pdu = client.Session.MaxPduSize;
            if (pdu >= 23) return Math.Min(pdu, 512);
            int notify = client.MaxNotificationSize;
            if (notify >= 20) return Math.Min(notify + 3, 512);
        }
        catch { /* 세션이 막 끊긴 경우 등: 보수적 기본값 */ }
        return 23;
    }

    private async Task DrainTxAsync()
    {
        await _txGate.WaitAsync(); // 동시 호출은 줄 서고, 뒤쪽은 빈 큐를 본다
        try
        {
            var waited = TimeSpan.Zero;
            while (true)
            {
                byte[]? next;
                lock (_txLock) next = _txQueue.Count > 0 ? _txQueue.Peek() : null;
                if (next == null || _tx == null) return;

                GattSubscribedClient? client = _tx.SubscribedClients.FirstOrDefault();
                if (client == null)
                {
                    // 구독 전이면 기다린다. 무한히 기다리지는 않는다.
                    if (waited > TimeSpan.FromSeconds(30))
                    {
                        Console.Error.WriteLine("구독한 폰이 없어 응답을 보내지 못했습니다 (30초).");
                        return;
                    }
                    await Task.Delay(100);
                    waited += TimeSpan.FromMilliseconds(100);
                    continue;
                }
                waited = TimeSpan.Zero;
                _lastTx = next;

                GattCommunicationStatus status = GattCommunicationStatus.Unreachable;
                for (int attempt = 0; attempt < 20; attempt++)
                {
                    try
                    {
                        GattClientNotificationResult r = await _tx.NotifyValueAsync(
                            CryptographicBuffer.CreateFromByteArray(next), client);
                        status = r.Status;
                    }
                    catch (Exception ex)
                    {
                        Console.Error.WriteLine(
                            $"알림 실패: {ex.GetType().Name} (0x{ex.HResult:X8}) {ex.Message}");
                        status = GattCommunicationStatus.Unreachable;
                    }
                    if (status == GattCommunicationStatus.Success) break;
                    await Task.Delay(100);
                }
                if (status != GattCommunicationStatus.Success)
                {
                    // 청크를 조용히 버리면 폰 쪽 조립이 깨진다. 큐에 남기고
                    // 이유를 말한 뒤 멈춘다. 재연결 리셋이 큐를 비운다.
                    Console.Error.WriteLine($"알림을 보내지 못했습니다 (GattCommunicationStatus = {status}).");
                    return;
                }
                lock (_txLock) { if (_txQueue.Count > 0) _txQueue.Dequeue(); }
                await Task.Delay(ChunkStagger);
            }
        }
        finally { _txGate.Release(); }
    }
}
