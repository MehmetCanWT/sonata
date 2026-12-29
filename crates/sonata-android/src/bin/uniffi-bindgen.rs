//! UniFFI binding generator CLI for `sonata-android`.
//!
//! 1. **Kotlin Bindings**: Invokes `uniffi::uniffi_bindgen_main()` so Gradle generates bindings
//!    guaranteed to match the compiled `libsonata_android.so` UniFFI version.

fn main() {
    uniffi::uniffi_bindgen_main();
    suppress_generated_kotlin_warnings();
}

fn suppress_generated_kotlin_warnings() {
    let mut args = std::env::args().skip(1);
    let mut out_dir = None;
    while let Some(arg) = args.next() {
        if arg == "--out-dir" {
            out_dir = args.next();
        } else if let Some(val) = arg.strip_prefix("--out-dir=") {
            out_dir = Some(val.to_string());
        }
    }
    let Some(dir) = out_dir else {
        return;
    };
    let path = std::path::Path::new(&dir).join("uniffi/sonata_android/sonata_android.kt");
    let Ok(content) = std::fs::read_to_string(&path) else {
        return;
    };
    const OLD_HEADER: &str = "@file:Suppress(\"NAME_SHADOWING\")";
    const NEW_HEADER: &str =
        "@file:Suppress(\"NAME_SHADOWING\", \"UNUSED_EXPRESSION\", \"REDUNDANT_CALL_OF_CONVERSION_METHOD\")";
    if content.contains(OLD_HEADER) && !content.contains(NEW_HEADER) {
        let updated = content.replacen(OLD_HEADER, NEW_HEADER, 1);
        let _ = std::fs::write(&path, updated);
    }
}
