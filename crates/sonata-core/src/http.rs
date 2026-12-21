//! Shared HTTP client builder configuring compiled Mozilla root CAs on Android
//! (bypassing `rustls-platform-verifier`'s mandatory JNI initialization while preserving
//! full WebPKI TLS verification) and default platform verification on desktop targets.

#[cfg(target_os = "android")]
fn android_root_certs() -> &'static [reqwest::Certificate] {
    static CERTS: std::sync::OnceLock<Vec<reqwest::Certificate>> = std::sync::OnceLock::new();
    CERTS
        .get_or_init(|| {
            webpki_root_certs::TLS_SERVER_ROOT_CERTS
                .iter()
                .filter_map(|cert| reqwest::Certificate::from_der(cert.as_ref()).ok())
                .collect()
        })
        .as_slice()
}

/// Modern desktop browser `User-Agent` shared by HTTP clients and extension runtime shims.
pub const SONATA_BROWSER_USER_AGENT: &str =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

/// Returns a `reqwest::ClientBuilder` using compiled Mozilla root CAs on Android and the
/// OS trust store on non-Android targets.
pub fn http_client_builder() -> reqwest::ClientBuilder {
    let builder = reqwest::Client::builder();
    #[cfg(target_os = "android")]
    let builder = builder.tls_certs_only(android_root_certs().iter().cloned());
    builder
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn http_client_builder_constructs_cleanly() {
        assert!(http_client_builder().build().is_ok());
        #[cfg(target_os = "android")]
        assert!(android_root_certs().len() > 100);
    }
}
