using System.Drawing;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace Aida.Shell;

/// <summary>
/// AIDA 的原生窗口壳（.NET 8 + WebView2）。
///
/// 只做一件事：把后端托管的页面装进一个属于自己的窗口里——任务栏图标、标题栏、
/// 托盘归属都是 AIDA，而不是"Edge 的某个应用窗口"。进程/端口/健康检查仍在
/// Python launcher 里，壳退出（关窗口）后由 launcher 决定是留在托盘还是整体退出。
/// </summary>
internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        var options = Options.Parse(args);
        if (string.IsNullOrWhiteSpace(options.Url))
        {
            MessageBox.Show("缺少 --url 参数", "AIDA", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return;
        }

        ApplicationConfiguration.Initialize();

        using var form = new Form
        {
            Text = options.Title,
            Width = options.Width,
            Height = options.Height,
            MinimumSize = new Size(960, 640),
            StartPosition = FormStartPosition.CenterScreen,
            BackColor = Color.FromArgb(246, 247, 249),
            Icon = LoadIcon(),
        };

        var web = new WebView2 { Dock = DockStyle.Fill };
        form.Controls.Add(web);

        form.Load += async (_, _) =>
        {
            try
            {
                var environment = await CoreWebView2Environment.CreateAsync(
                    browserExecutableFolder: null,
                    userDataFolder: options.Profile);
                await web.EnsureCoreWebView2Async(environment);
                // 应用窗口不需要浏览器快捷键那套；保留右键菜单便于复制日志
                web.CoreWebView2.Settings.AreDevToolsEnabled = options.DevTools;
                web.CoreWebView2.Settings.IsStatusBarEnabled = false;
                web.CoreWebView2.Settings.AreDefaultContextMenusEnabled = true;
                web.CoreWebView2.Navigate(options.Url);
            }
            catch (Exception ex)
            {
                // WebView2 Runtime 缺失/被策略禁用：给出可操作的提示，而不是静默空白窗口
                MessageBox.Show(
                    "无法启动内置浏览器（WebView2）。\n请安装 Microsoft Edge WebView2 Runtime 后重试。\n\n"
                    + ex.Message,
                    "AIDA", MessageBoxButtons.OK, MessageBoxIcon.Error);
                form.Close();
            }
        };

        Application.Run(form);
    }

    private static Icon? LoadIcon()
    {
        try
        {
            return Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        }
        catch
        {
            return null;
        }
    }

    private sealed record Options(string Url, string Title, int Width, int Height, string? Profile, bool DevTools)
    {
        public static Options Parse(string[] args)
        {
            string url = "";
            string title = "AIDA · 个人 AI Agent";
            int width = 1280;
            int height = 860;
            string? profile = null;
            bool devTools = false;

            for (int i = 0; i < args.Length; i++)
            {
                // 同时接受 `--key=value`（Python launcher 用这种）与 `--key value`
                string key = args[i];
                string value = "";
                int eq = key.IndexOf('=');
                if (eq > 0)
                {
                    value = key[(eq + 1)..];
                    key = key[..eq];
                }
                else if (i + 1 < args.Length && !args[i + 1].StartsWith("--", StringComparison.Ordinal))
                {
                    value = args[++i];
                }

                switch (key)
                {
                    case "--url": url = value; break;
                    case "--title": title = value; break;
                    case "--width": int.TryParse(value, out width); break;
                    case "--height": int.TryParse(value, out height); break;
                    case "--profile": profile = value; break;
                    case "--devtools": devTools = true; break;
                }
            }

            // WebView2 要求一个可写目录；没传就放在 %LOCALAPPDATA%\AIDA\browser-native
            profile ??= Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "AIDA", "browser-native");
            Directory.CreateDirectory(profile);

            return new Options(url, title, Math.Max(960, width), Math.Max(640, height),
                profile, devTools);
        }
    }
}
