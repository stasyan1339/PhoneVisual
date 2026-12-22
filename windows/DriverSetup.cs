using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;

internal static class DriverSetup
{
    const string Title = "PhoneVisual · Archer T3U Plus";
    const string HardwareId = @"USB\VID_2357&PID_0138";
    static UsbAdapter[] Adapters() => UsbProbe.Read().Where(a => a.Id == "2357:0138").ToArray();

    internal static void Offer(bool interactive = false)
    {
        if (Adapters() is not [{ Driver: var driver }])
        {
            if (interactive) NativeDialog.Show(IntPtr.Zero, "Подключите ровно один Archer T3U Plus (2357:0138).", Title, 0x40);
            return;
        }
        if (driver.Equals("WinUSB", StringComparison.OrdinalIgnoreCase))
        {
            if (interactive) NativeDialog.Show(IntPtr.Zero, "WinUSB уже активен.", Title, 0x40);
            return;
        }
        if (NativeDialog.Show(IntPtr.Zero, "Заменить драйвер Archer T3U Plus (2357:0138) на WinUSB?\n\nФункция Wi-Fi будет недоступна до возврата штатного драйвера.", Title, 0x124) != 6)
            return;
        try
        {
            using var helper = Process.Start(new ProcessStartInfo(Environment.ProcessPath!, "--install-winusb")
            {
                UseShellExecute = true,
                Verb = "runas"
            });
            helper?.WaitForExit();
        }
        catch (Win32Exception error) when (error.NativeErrorCode == 1223) { }
    }

    internal static void Install()
    {
        try
        {
            if (Adapters().Length != 1)
                throw new InvalidOperationException("Подключите ровно один Archer T3U Plus (2357:0138).");

            var directory = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "INF");
            foreach (var inf in Directory.EnumerateFiles(directory, "oem*.inf"))
            {
                var storePath = new StringBuilder(1024);
                var content = File.ReadAllText(inf);
                if (!content.Contains("VID_2357&PID_0138", StringComparison.OrdinalIgnoreCase) ||
                    !content.Contains("Include = winusb.inf", StringComparison.OrdinalIgnoreCase) ||
                    !SetupGetInfDriverStoreLocation(inf, IntPtr.Zero, null, storePath, (uint)storePath.Capacity, out _))
                    continue;

                Apply(storePath.ToString());
                return;
            }

            var bundled = Path.Combine(AppContext.BaseDirectory, "driver", "802.11ac_NIC.inf");
            if (!File.Exists(bundled))
                throw new InvalidOperationException("Пакет привязки WinUSB отсутствует в этой сборке.");
            Apply(bundled);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or InvalidOperationException or Win32Exception)
        {
            NativeDialog.Show(IntPtr.Zero, $"{error.Message}\n\nЕсли Windows не приняла встроенный пакет, воспользуйтесь инструкцией «Как подключить USB».", Title, 0x10);
            Environment.ExitCode = 1;
        }
    }

    static void Apply(string inf)
    {
        if (!UpdateDriverForPlugAndPlayDevices(IntPtr.Zero, HardwareId, inf, 1, out var reboot))
        {
            var code = Marshal.GetLastWin32Error();
            throw new InvalidOperationException($"Windows отклонила привязку WinUSB (0x{unchecked((uint)code):X8}).", new Win32Exception(code));
        }

        var ready = Adapters() is [{ Driver: var installed }] && installed.Equals("WinUSB", StringComparison.OrdinalIgnoreCase);
        NativeDialog.Show(IntPtr.Zero, reboot ? "WinUSB установлен. Перезагрузите Windows." :
            ready ? "WinUSB активен." : "Переподключите Archer и проверьте драйвер в PhoneVisual.", Title, 0x40);
    }

    [DllImport("setupapi.dll", EntryPoint = "SetupGetInfDriverStoreLocationW", CharSet = CharSet.Unicode)]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool SetupGetInfDriverStoreLocation(string inf, IntPtr platform, string? locale,
        StringBuilder storePath, uint size, out uint required);

    [DllImport("newdev.dll", EntryPoint = "UpdateDriverForPlugAndPlayDevicesW", CharSet = CharSet.Unicode, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool UpdateDriverForPlugAndPlayDevices(IntPtr window, string hardwareId, string inf,
        uint flags, [MarshalAs(UnmanagedType.Bool)] out bool reboot);
}
