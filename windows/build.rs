fn main() {
    #[cfg(windows)]
    {
        let ico = std::path::Path::new("assets/app_icon.ico");
        let mut res = winres::WindowsResource::new();
        res.set("ProductName", "Cook County Release Monitor");
        res.set(
            "FileDescription",
            "Cook County Release Monitor (Windows Service & Desktop App)",
        );
        res.set("LegalCopyright", "Independent Community Support Tool");
        if ico.is_file() {
            res.set_icon("assets/app_icon.ico");
        }
        let _ = res.compile();
    }
}
