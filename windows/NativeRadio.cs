using System.Buffers;
using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net.WebSockets;
using System.Text;

internal static class NativeRadio
{
    private static readonly string Executable = Path.Combine(AppContext.BaseDirectory, "PhoneVisual.Radio.exe");
    private static readonly SemaphoreSlim Device = new(1);
    private static readonly ConcurrentQueue<string> Log = new();

    internal static IResult Availability() => Results.Json(new { available = File.Exists(Executable) });
    internal static IResult Diagnostics() => Results.Json(Log.ToArray());

    internal static async Task StreamAsync(HttpContext http, IHostApplicationLifetime host)
    {
        if (!http.WebSockets.IsWebSocketRequest ||
            http.Request.Headers.Origin != $"http://127.0.0.1:{http.Connection.LocalPort}")
        {
            http.Response.StatusCode = 403;
            return;
        }
        if (!File.Exists(Executable) || !await Device.WaitAsync(0))
        {
            http.Response.StatusCode = 503;
            return;
        }
        try
        {
            using var socket = await http.WebSockets.AcceptWebSocketAsync();
            using var process = Process.Start(new ProcessStartInfo(Executable)
            {
                UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true
            }) ?? throw new InvalidOperationException("Failed to start native receiver");
            Log.Clear();
            process.ErrorDataReceived += (sender, entry) =>
            {
                if (entry.Data is null) return;
                Log.Enqueue(entry.Data);
                while (Log.Count > 256) Log.TryDequeue(out _);
            };
            process.BeginErrorReadLine();
            using var stop = CancellationTokenSource.CreateLinkedTokenSource(http.RequestAborted, host.ApplicationStopping);
            var input = ReadCommands(socket, process.StandardInput, stop.Token);
            var output = SendEvents(socket, process.StandardOutput.BaseStream, stop.Token);
            try
            {
                await Task.WhenAny(input, output);
            }
            finally
            {
                await stop.CancelAsync();
                process.StandardInput.Close();
                if (!process.WaitForExit(3000)) process.Kill();
                try { await Task.WhenAll(input, output); }
                catch (Exception e) when (e is IOException or OperationCanceledException or WebSocketException) { }
            }
        }
        finally { Device.Release(); }
    }

    private static async Task ReadCommands(WebSocket socket, StreamWriter stdin, CancellationToken stop)
    {
        var buffer = new byte[256];
        while (socket.State == WebSocketState.Open)
        {
            var received = await socket.ReceiveAsync(buffer.AsMemory(), stop);
            if (received.MessageType != WebSocketMessageType.Text || !received.EndOfMessage) return;
            var command = Encoding.UTF8.GetString(buffer, 0, received.Count);
            if (command.Contains('\r') || command.Contains('\n')) return;
            await stdin.WriteLineAsync(command.AsMemory(), stop);
            await stdin.FlushAsync(stop);
        }
    }

    private static async Task SendEvents(WebSocket socket, Stream stdout, CancellationToken stop)
    {
        var header = new byte[4];
        while (socket.State == WebSocketState.Open)
        {
            await stdout.ReadExactlyAsync(header, stop);
            var tag = BinaryPrimitives.ReadUInt32LittleEndian(header);
            var size = (int)(tag & 0x7fffffff);
            if (size <= 0 || size > 16 * 1024 * 1024) throw new IOException("Invalid receiver message size");
            var payload = ArrayPool<byte>.Shared.Rent(size);
            try
            {
                await stdout.ReadExactlyAsync(payload.AsMemory(0, size), stop);
                var type = (tag & 0x80000000) != 0 ? WebSocketMessageType.Binary : WebSocketMessageType.Text;
                await socket.SendAsync(payload.AsMemory(0, size), type, true, stop);
            }
            finally { ArrayPool<byte>.Shared.Return(payload); }
        }
    }
}
