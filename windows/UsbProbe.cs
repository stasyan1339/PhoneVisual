using System.Buffers.Binary;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

internal record UsbAdapter(string Name, string Id, string Revision, string Driver, string Speed);

internal static class UsbProbe
{
    private static readonly Guid HubInterface = new("f18a0e88-c30c-11d0-8815-00a0c906bed8");
    private const uint PresentUsb = 0x101;

    public static UsbAdapter[] Read()
    {
        if (CM_Get_Device_ID_List_Size(out var size, "USB", PresentUsb) != 0) return [];
        var buffer = new char[size];
        if (CM_Get_Device_ID_List("USB", buffer, size, PresentUsb) != 0) return [];
        var result = new List<UsbAdapter>();
        foreach (var id in Split(buffer))
        {
            var parts = id.Split('\\');
            if (parts.Length < 3) continue;
            var usbId = parts[1].ToUpperInvariant();
            var name = usbId switch
            {
                "VID_2357&PID_0138" => "TP-Link Archer T3U Plus",
                "VID_2357&PID_012D" => "TP-Link Archer T3U",
                "VID_2357&PID_0115" => "TP-Link Archer T4U v3",
                "VID_0BDA&PID_B812" => "Realtek RTL8812BU",
                _ => null
            };
            if (name is null || CM_Locate_DevNode(out var node, id, 0) != 0) continue;
            var hardware = StringProperty(node, 2);
            var revision = hardware.IndexOf("&REV_", StringComparison.OrdinalIgnoreCase);
            var release = revision >= 0 && hardware.Length >= revision + 9 ? hardware.Substring(revision + 5, 4) : "";
            var vid = Convert.ToUInt16(usbId.Substring(4, 4), 16);
            var pid = Convert.ToUInt16(usbId.Substring(13, 4), 16);
            result.Add(new(name, $"{vid:X4}:{pid:X4}", release, StringProperty(node, 5), Speed(node, vid, pid)));
        }
        return result.ToArray();
    }

    private static string Speed(uint node, ushort vid, ushort pid)
    {
        var property = Property(node, 0x1d);
        if (property.Length < 4 || CM_Get_Parent(out var parent, node, 0) != 0) return "";
        var port = BinaryPrimitives.ReadUInt32LittleEndian(property);
        if (port == 0) return "";
        var hubId = new char[512];
        if (CM_Get_Device_ID(parent, hubId, (uint)hubId.Length, 0) != 0) return "";
        var id = Split(hubId).FirstOrDefault();
        if (id is null) return "";
        var guid = HubInterface;
        if (CM_Get_Device_Interface_List_Size(out var length, ref guid, id, 0) != 0) return "";
        var paths = new char[length];
        if (CM_Get_Device_Interface_List(ref guid, id, paths, length, 0) != 0) return "";
        foreach (var path in Split(paths))
        {
            using var hub = CreateFile(path, 0x40000000, 3, IntPtr.Zero, 3, 0, IntPtr.Zero);
            if (hub.IsInvalid) continue;
            var ex = new byte[4096];
            BinaryPrimitives.WriteUInt32LittleEndian(ex, port);
            // Connection index (4 bytes), followed by the standard device descriptor and speed.
            if (!Io(hub, 274, ex) ||
                BinaryPrimitives.ReadUInt16LittleEndian(ex.AsSpan(12)) != vid ||
                BinaryPrimitives.ReadUInt16LittleEndian(ex.AsSpan(14)) != pid) continue;
            var v2 = new byte[16];
            BinaryPrimitives.WriteUInt32LittleEndian(v2, port);
            BinaryPrimitives.WriteUInt32LittleEndian(v2.AsSpan(4), 16);
            BinaryPrimitives.WriteUInt32LittleEndian(v2.AsSpan(8), 4);
            var flags = Io(hub, 279, v2) ? v2[12] : 0;
            if ((flags & 4) != 0) return "SuperSpeedPlus";
            if ((flags & 1) != 0 || ex[23] == 3) return "SuperSpeed (5 Gbit/s)";
            return ex[23] switch
            {
                2 => "High-Speed (480 Mbit/s)",
                1 => "Full-Speed (12 Mbit/s)",
                0 => "Low-Speed (1.5 Mbit/s)",
                _ => ""
            };
        }
        return "";
    }

    private static bool Io(SafeFileHandle h, uint function, byte[] data) =>
        DeviceIoControl(h, (0x22u << 16) | (function << 2), data, (uint)data.Length,
            data, (uint)data.Length, out _, IntPtr.Zero);
    private static string[] Split(char[] bytes) => new string(bytes).Split('\0', StringSplitOptions.RemoveEmptyEntries);
    private static string StringProperty(uint node, uint key) => Encoding.Unicode.GetString(Property(node, key)).Split('\0')[0];
    private static byte[] Property(uint node, uint key)
    {
        var data = new byte[1024];
        uint length = (uint)data.Length;
        return CM_Get_DevNode_Registry_Property(node, key, out _, data, ref length, 0) == 0 ? data[..(int)length] : [];
    }

    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Get_Device_ID_List_Size(out uint size, string filter, uint flags);
    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Get_Device_ID_List(string filter, [Out] char[] data, uint length, uint flags);
    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Locate_DevNode(out uint node, string id, uint flags);
    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Get_DevNode_Registry_Property(uint node, uint key, out uint kind, [Out] byte[] data, ref uint size, uint flags);
    [DllImport("cfgmgr32")] private static extern uint CM_Get_Parent(out uint parent, uint node, uint flags);
    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Get_Device_ID(uint node, [Out] char[] id, uint length, uint flags);
    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Get_Device_Interface_List_Size(out uint length, ref Guid guid, string? id, uint flags);
    [DllImport("cfgmgr32", CharSet = CharSet.Unicode)] private static extern uint CM_Get_Device_Interface_List(ref Guid guid, string? id, [Out] char[] paths, uint length, uint flags);
    [DllImport("kernel32", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern SafeFileHandle CreateFile(string path, uint access, uint share, IntPtr security, uint mode, uint flags, IntPtr template);
    [DllImport("kernel32", SetLastError = true)]
    private static extern bool DeviceIoControl(SafeFileHandle file, uint code, byte[] input, uint inputSize,
        [Out] byte[] output, uint outputSize, out uint returned, IntPtr overlapped);
}

