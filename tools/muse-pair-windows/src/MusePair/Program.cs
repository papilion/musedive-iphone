using System.Text;
using MusePair.Core;
using Windows.Devices.Bluetooth;
using Windows.Devices.Radios;

// Muse 페어링 헬퍼 (Windows). 이 PC가 BLE GATT 서버로 광고하고, 공식 Muse 앱이
// 있는 폰이 커뮤니티 기기로 골라 주면 자격증명을 받아 서버에서 검증한 뒤
// 페어링 JSON 파일을 쓴다. 그 파일을 MuseDive Android 앱에 가져온다.
//
// 프로토콜(암호 상태기계, 프레이밍, 호스트 허용 목록)은 전부 MusePair.Core에
// 있고 Android판 protocol 패키지와 같은 계약이다. 여기와 BleServer.cs는
// 콘솔 UI와 WinRT 전송만 맡는다.
//
// 토큰은 화면·파일·로그·명령행 어디에도 남기지 않는다. 명령행 인자는 출력
// 경로와 타임아웃뿐이다.

internal static class Program
{
    public const string Version = "0.1.0";

    private static async Task<int> Main(string[] args)
    {
        try { Console.OutputEncoding = Encoding.UTF8; } catch { /* 리다이렉트된 콘솔 */ }

        string outPath = Path.Combine(AppContext.BaseDirectory, "muse-pairing.json");
        int timeoutMinutes = 10;
        for (int i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--help" or "-h":
                    Console.WriteLine(
                        "사용법: muse-pair [--out <경로>] [--timeout-minutes <분>]\n" +
                        "  --out               페어링 JSON 경로 (기본: 실행 폴더의 muse-pairing.json)\n" +
                        "  --timeout-minutes   폰을 기다리는 시간 (기본 10)\n" +
                        "SDK 토큰은 실행 중에 가려진 입력으로만 받습니다. 인자로 주지 마세요.");
                    return 0;
                case "--out" when i + 1 < args.Length:
                    outPath = Path.GetFullPath(args[++i]);
                    break;
                case "--timeout-minutes" when i + 1 < args.Length
                        && int.TryParse(args[i + 1], out int m) && m > 0:
                    timeoutMinutes = m;
                    i++;
                    break;
                default:
                    Console.Error.WriteLine($"모르는 인자입니다: {args[i]}  (--help 참고)");
                    return 2;
            }
        }

        Console.WriteLine($"Muse 페어링 헬퍼 (Windows) v{Version}");
        Console.WriteLine();
        Console.WriteLine("이 PC가 블루투스 LE 기기처럼 광고합니다. Muse 앱이 있는 폰에서");
        Console.WriteLine("커뮤니티 기기를 허용하고 이 PC를 고르면, 받은 자격증명을 서버에서");
        Console.WriteLine("검증한 뒤 페어링 JSON 파일을 씁니다. 그 파일을 MuseDive Android");
        Console.WriteLine("앱의 페어링 열기 → 파일에서 가져오기로 넣으세요.");
        Console.WriteLine();
        Console.WriteLine($"이 PC 이름: {Environment.MachineName}");
        Console.WriteLine("Windows는 앱이 블루투스 광고 이름을 바꿀 수 없어서, 광고에는");
        Console.WriteLine("서비스 UUID와 이 PC의 친숙한 이름이 실립니다. Muse 앱 목록에서는");
        Console.WriteLine("위 이름(또는 설정의 PC 이름)으로 찾으세요. MG- 로 시작하는 이름이");
        Console.WriteLine("아니어도 목록에 뜨는지는 아직 실기기로 검증되지 않았습니다.");
        Console.WriteLine("안 뜨면 README의 문제 해결 표를 보세요 (PC 이름 임시 변경 등).");
        Console.WriteLine();

        // 덮어쓰기 확인은 광고 전에 한다. 폰이 자격증명을 보낸 뒤에 콘솔 입력을
        // 기다리면 폰 쪽 타임아웃에 걸릴 수 있다.
        if (File.Exists(outPath))
        {
            Console.WriteLine($"이미 있는 파일입니다: {outPath}");
            Console.Write("덮어쓸까요? [y/N] ");
            string? answer = Console.ReadLine();
            if (!string.Equals(answer?.Trim(), "y", StringComparison.OrdinalIgnoreCase))
            {
                string dir = Path.GetDirectoryName(outPath) ?? ".";
                string stem = Path.GetFileNameWithoutExtension(outPath);
                outPath = Path.Combine(dir,
                    $"{stem}-{DateTime.Now:yyyyMMdd-HHmmss}{Path.GetExtension(outPath)}");
                Console.WriteLine($"덮어쓰지 않습니다. 새 파일에 씁니다: {outPath}");
            }
            Console.WriteLine();
        }

        string? token = ReadSdkToken();
        if (token == null) return 2;

        if (!await CheckAdapterAsync()) return 1;

        var server = new BleServer(new PairingSession(token), outPath);
        // 토큰 문자열은 세션이 들고 있는 것 말고는 여기서 더 참조하지 않는다.
        token = null;

        using var cancel = new CancellationTokenSource();
        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true; // 광고를 정리하고 끝낸다
            cancel.Cancel();
        };

        try
        {
            return await server.RunAsync(TimeSpan.FromMinutes(timeoutMinutes), cancel.Token);
        }
        catch (Exception ex)
        {
            // 상태 코드만이 아니라 이유까지: HRESULT와 메시지를 함께 보여 준다.
            Console.Error.WriteLine(
                $"실패했습니다: {ex.GetType().Name} (HRESULT 0x{ex.HResult:X8}) {ex.Message}");
            return 1;
        }
        finally
        {
            server.Stop();
        }
    }

    /// <summary>가려진 입력. 붙여넣기도 키 입력으로 들어오므로 그대로 된다.</summary>
    private static string? ReadSdkToken()
    {
        Console.WriteLine("Muse SDK 토큰(mgst_…)을 붙여넣고 Enter를 누르세요.");
        Console.WriteLine("화면에 표시되지 않고, 파일·로그·명령행에도 남기지 않습니다.");
        Console.Write("토큰: ");
        var sb = new StringBuilder();
        while (true)
        {
            ConsoleKeyInfo key;
            try { key = Console.ReadKey(intercept: true); }
            catch (InvalidOperationException)
            {
                // 입력이 리다이렉트된 콘솔: 가릴 수 없으므로 받지 않는다.
                Console.WriteLine();
                Console.Error.WriteLine("대화형 콘솔에서 실행해 주세요 (토큰을 가려서 받을 수 없습니다).");
                return null;
            }
            if (key.Key == ConsoleKey.Enter) break;
            if (key.Key == ConsoleKey.Backspace)
            {
                if (sb.Length > 0) sb.Length--;
                continue;
            }
            if (!char.IsControl(key.KeyChar)) sb.Append(key.KeyChar);
        }
        Console.WriteLine();
        string token = sb.ToString().Trim();
        sb.Clear();
        if (!token.StartsWith("mgst_", StringComparison.Ordinal) || token.Length < 12)
        {
            Console.Error.WriteLine("mgst_ 로 시작하는 Muse SDK 토큰이 아닙니다. 다시 실행해 주세요.");
            return null;
        }
        Console.WriteLine($"토큰을 받았습니다 ({token.Length}자, 내용은 표시하지 않음).");
        Console.WriteLine();
        return token;
    }

    /// <summary>어댑터·LE·주변기기 역할·라디오 상태를 광고 전에 확인한다.</summary>
    private static async Task<bool> CheckAdapterAsync()
    {
        BluetoothAdapter? adapter = await BluetoothAdapter.GetDefaultAsync();
        if (adapter == null)
        {
            Console.Error.WriteLine("블루투스 어댑터를 찾지 못했습니다 (GetDefaultAsync = null).");
            Console.Error.WriteLine("장치 관리자에서 블루투스가 켜져 있는지, 비행기 모드가 아닌지 확인하세요.");
            return false;
        }
        if (!adapter.IsLowEnergySupported)
        {
            Console.Error.WriteLine("이 어댑터는 블루투스 LE를 지원하지 않습니다 (IsLowEnergySupported = false).");
            return false;
        }
        if (!adapter.IsPeripheralRoleSupported)
        {
            Console.Error.WriteLine("이 어댑터/드라이버는 BLE 주변기기 역할(광고+GATT 서버)을 지원하지 않습니다");
            Console.Error.WriteLine("(IsPeripheralRoleSupported = false). Windows 10 1709 이상과 주변기기 역할을");
            Console.Error.WriteLine("지원하는 하드웨어·드라이버가 필요합니다. 드라이버 업데이트를 해 보거나,");
            Console.Error.WriteLine("두 번째 폰으로 블루투스 페어링하는 길(ANDROID.md 길 3)을 쓰세요.");
            return false;
        }
        Radio? radio = await adapter.GetRadioAsync();
        if (radio != null && radio.State != RadioState.On)
        {
            Console.Error.WriteLine($"블루투스가 켜져 있지 않습니다 (Radio.State = {radio.State}).");
            Console.Error.WriteLine("설정 → Bluetooth 및 장치에서 블루투스를 켜고 다시 실행하세요.");
            return false;
        }
        Console.WriteLine("블루투스 어댑터 확인: LE 지원, 주변기기 역할 지원, 켜짐.");
        return true;
    }
}
