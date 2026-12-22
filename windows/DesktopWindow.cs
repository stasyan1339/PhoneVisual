using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

internal static class DesktopWindow
{
    internal static Task ShowAsync(string location, CancellationToken stopping)
    {
        var completed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var thread = new Thread(() =>
        {
            try
            {
                using var icon = Icon.ExtractAssociatedIcon(Environment.ProcessPath!);
                using var window = new Form
                {
                    Text = "PhoneVisual", Icon = icon, Width = 1280, Height = 880,
                    BackColor = Color.FromArgb(17, 20, 22), StartPosition = FormStartPosition.CenterScreen
                };
                window.HandleCreated += (_, _) => StyleCaption(window.Handle);
                using var view = new WebView2 { Dock = DockStyle.Fill };
                window.Controls.Add(view);
                var origin = new Uri(location);
                bool Local(string address) => Uri.TryCreate(address, UriKind.Absolute, out var uri)
                    && uri.GetLeftPart(UriPartial.Authority) == origin.GetLeftPart(UriPartial.Authority);

                window.Shown += async (_, _) =>
                {
                    try
                    {
                        var profile = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PhoneVisual", "WebView2");
                        var environment = await CoreWebView2Environment.CreateAsync(userDataFolder: profile);
                        await view.EnsureCoreWebView2Async(environment);
                        var browser = view.CoreWebView2;
                        browser.NavigationStarting += (_, navigation) => navigation.Cancel = !Local(navigation.Uri);
                        browser.NewWindowRequested += (_, popup) =>
                        {
                            popup.Handled = true;
                            if (popup.IsUserInitiated && Uri.TryCreate(popup.Uri, UriKind.Absolute, out var uri) && uri.Scheme == "https")
                                Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true })?.Dispose();
                        };
                        browser.WebMessageReceived += async (_, message) =>
                        {
                            if (!Local(message.Source) || message.WebMessageAsJson != "\"prepare-winusb\"") return;
                            try { await Task.Run(() => DriverSetup.Offer(interactive: true)); }
                            finally
                            {
                                if (!view.IsDisposed) browser.PostWebMessageAsString("refresh-usb");
                            }
                        };
                        browser.Navigate(origin.AbsoluteUri);
                    }
                    catch (Exception error)
                    {
                        completed.TrySetException(error);
                        window.Close();
                    }
                };
                _ = window.Handle;
                using var registration = stopping.Register(() =>
                {
                    if (!window.IsDisposed) window.BeginInvoke(window.Close);
                });
                Application.Run(window);
                completed.TrySetResult();
            }
            catch (Exception error) { completed.TrySetException(error); }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        return completed.Task;
    }

    private static void StyleCaption(IntPtr handle)
    {
        if (SystemInformation.HighContrast) return;
        const int ImmersiveDarkMode = 20;
        const int CaptionColor = 35;
        const int CaptionTextColor = 36;
        DwmSetWindowAttribute(handle, ImmersiveDarkMode, 1, sizeof(int));
        DwmSetWindowAttribute(handle, CaptionColor, ColorTranslator.ToWin32(Color.FromArgb(17, 20, 22)), sizeof(int));
        DwmSetWindowAttribute(handle, CaptionTextColor, ColorTranslator.ToWin32(Color.FromArgb(238, 241, 241)), sizeof(int));
    }

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr handle, int attribute, in int value, int size);
}
