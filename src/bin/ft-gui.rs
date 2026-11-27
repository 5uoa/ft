// Windows 下以 GUI 子系统编译：双击启动不创建控制台窗口，纯图形界面运行。
#![cfg_attr(windows, windows_subsystem = "windows")]

fn main() {
    if let Err(e) = ft::gui::run() {
        // 无控制台环境（Windows GUI 子系统 / macOS .app）看不到 stderr，改为弹窗提示
        rfd::MessageDialog::new()
            .set_title("ft 文件传输")
            .set_description(format!("启动失败：{e:#}"))
            .show();
        std::process::exit(1);
    }
}
