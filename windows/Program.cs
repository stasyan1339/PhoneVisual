using System.Net;
using Microsoft.AspNetCore.Connections;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.StaticFiles;
using Microsoft.Extensions.FileProviders;

const string Identity = "PhoneVisual Windows";
const int DefaultPort = 7359;
var serveOnly = args.Contains("--serve");
var portArg = Array.IndexOf(args, "--port");
var port = DefaultPort;
if (portArg >= 0 && portArg + 1 < args.Length && int.TryParse(args[portArg + 1], out var requestedPort))
    port = requestedPort;

try
{
    if (args.Contains("--install-winusb"))
    {
        DriverSetup.Install();
        return;
    }
    if (!serveOnly) DriverSetup.Offer();
    try { await RunAsync(port); }
    catch (IOException error) when (!serveOnly && portArg < 0 && error.InnerException is AddressInUseException)
    {
        await RunAsync(0);
    }
}
catch (Exception error)
{
    var log = Path.Combine(AppContext.BaseDirectory, "startup-error.log");
    try { File.WriteAllText(log, error.ToString()); }
    catch (IOException) { }
    catch (UnauthorizedAccessException) { }
    NativeDialog.Show(IntPtr.Zero, $"{error.Message}\n{log}", Identity, 0x10);
    Environment.ExitCode = 1;
}

async Task RunAsync(int listenPort)
{
    var web = Path.Combine(AppContext.BaseDirectory, "www");
    var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions
    {
        ContentRootPath = AppContext.BaseDirectory,
        WebRootPath = web
    });
    builder.Logging.ClearProviders();
    builder.WebHost.ConfigureKestrel(server => server.Listen(IPAddress.Loopback, listenPort));
    await using var app = builder.Build();
    app.Use(async (http, next) =>
    {
        http.Response.Headers["Cross-Origin-Opener-Policy"] = "same-origin";
        http.Response.Headers["Cross-Origin-Embedder-Policy"] = "require-corp";
        http.Response.Headers["Cache-Control"] = "no-store";
        await next();
    });
    app.MapGet("/", () => Results.File(Path.Combine(web, "index.html"), "text/html; charset=utf-8"));
    app.MapGet("/zasechka/{**path}", () => Results.Redirect("/#racePanel"));
    var zasechka = new HttpClient(new HttpClientHandler { UseProxy = false, AllowAutoRedirect = false })
    {
        Timeout = TimeSpan.FromSeconds(2),
        MaxResponseContentBufferSize = 32768,
    };
    app.Lifetime.ApplicationStopped.Register(zasechka.Dispose);
    app.MapMethods("/api/zasechka/{operation}", ["GET", "POST"], async (HttpContext http, string operation) =>
    {
        if (http.Request.Host.Host != "127.0.0.1" || http.Request.Host.Port != http.Connection.LocalPort ||
            !string.Equals(http.Request.Headers["X-PhoneVisual"], "1", StringComparison.Ordinal) ||
            !string.Equals(http.Request.Headers["Sec-Fetch-Site"], "same-origin", StringComparison.Ordinal))
            return Results.StatusCode(403);

        var write = HttpMethods.IsPost(http.Request.Method);
        if (write ? operation is not ("config" or "race") : operation is not ("picture" or "config" or "live"))
            return Results.NotFound();

        using var request = new HttpRequestMessage(write ? HttpMethod.Post : HttpMethod.Get, "http://192.168.4.1/api/" + operation);
        if (operation == "picture") request.Headers.Add("Origin", "https://pvisual.fpvs.workers.dev");
        if (write)
        {
            if (http.Request.ContentLength is not (> 0 and <= 32768) ||
                !string.Equals(http.Request.ContentType, "application/json", StringComparison.OrdinalIgnoreCase))
                return Results.BadRequest();

            using var body = new MemoryStream();
            await http.Request.Body.CopyToAsync(body, http.RequestAborted);
            request.Content = new ByteArrayContent(body.ToArray());
            request.Content.Headers.ContentType = new("application/json");
        }

        try
        {
            using var response = await zasechka.SendAsync(request, http.RequestAborted);
            if (response.StatusCode == HttpStatusCode.BadRequest && write)
                return Results.Text(await response.Content.ReadAsStringAsync(http.RequestAborted), statusCode: 400);
            if (!response.IsSuccessStatusCode || response.Content.Headers.ContentType?.MediaType != "application/json")
                return Results.StatusCode(502);
            return Results.Bytes(await response.Content.ReadAsByteArrayAsync(http.RequestAborted), "application/json");
        }
        catch (Exception error) when (error is HttpRequestException or TaskCanceledException)
        {
            return Results.StatusCode(502);
        }
    });
    app.MapGet("/api/usb", UsbProbe.Read);
    app.MapGet("/api/health", () => Results.Text(Identity));
    app.UseWebSockets();
    app.MapGet("/api/native-radio", NativeRadio.Availability);
    app.MapGet("/api/native-radio/diagnostics", NativeRadio.Diagnostics);
    app.MapGet("/api/native-radio/stream", NativeRadio.StreamAsync);
    app.MapPost("/api/shutdown", (HttpContext http, IHostApplicationLifetime lifetime) =>
    {
        var expected = $"http://127.0.0.1:{http.Connection.LocalPort}";
        if (!string.Equals(http.Request.Headers.Origin, expected, StringComparison.Ordinal))
            return Results.StatusCode(403);
        http.Response.OnCompleted(() =>
        {
            lifetime.StopApplication();
            return Task.CompletedTask;
        });
        return Results.NoContent();
    });
    var types = new FileExtensionContentTypeProvider();
    types.Mappings[".wasm"] = "application/wasm";
    types.Mappings[".js"] = "text/javascript; charset=utf-8";
    app.UseStaticFiles(new StaticFileOptions { FileProvider = new PhysicalFileProvider(web), ContentTypeProvider = types });
    await app.StartAsync();

    if (!serveOnly)
    {
        var location = app.Services.GetRequiredService<IServer>().Features.Get<IServerAddressesFeature>()!.Addresses.Single();
        try { await DesktopWindow.ShowAsync(location, app.Lifetime.ApplicationStopping); }
        finally { await app.StopAsync(); }
        return;
    }
    await app.WaitForShutdownAsync();
}

internal static class NativeDialog
{
    [System.Runtime.InteropServices.DllImport("user32.dll", EntryPoint = "MessageBoxW", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    internal static extern int Show(IntPtr window, string text, string caption, uint type);
}
