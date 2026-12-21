use gpui::{AppContext, Context, Entity, Global};
use sonata_core::paths::CorePaths;
use sonata_core::providers::catalog::AccountProfile;
use sonata_core::providers::deezer::{DeezerClient, DeezerSession, auth::extract_arl_value};

/// SONATA-BACKEND: deezer-auth
pub struct DeezerAuth {
    client: DeezerClient,
    paths: CorePaths,
    profile: Option<AccountProfile>,
    busy: bool,
    error: Option<String>,
}

impl DeezerAuth {
    pub fn new(paths: CorePaths) -> Self {
        let profile = DeezerSession::load(&paths).map(|session| session.to_account_profile());
        Self {
            client: DeezerClient::new(reqwest::Client::new(), paths.clone()),
            paths,
            profile,
            busy: false,
            error: None,
        }
    }

    pub fn profile(&self) -> Option<&AccountProfile> {
        self.profile.as_ref()
    }

    pub fn busy(&self) -> bool {
        self.busy
    }

    pub fn error(&self) -> Option<&str> {
        self.error.as_deref()
    }

    pub fn sign_in(&mut self, raw_arl: String, cx: &mut Context<Self>) {
        let Some(arl) = extract_arl_value(&raw_arl) else {
            self.error = Some("Paste a Deezer ARL cookie.".into());
            cx.notify();
            return;
        };
        self.error = None;
        self.busy = true;
        let client = self.client.clone();
        let paths = self.paths.clone();
        cx.notify();
        cx.spawn(async move |this, cx| {
            let result = client.sign_in_with_arl(&arl).await;
            let _ = this.update(cx, |this, cx| {
                this.busy = false;
                match result {
                    Ok(profile) => {
                        let saved = DeezerSession::load(&paths)
                            .map(|session| session.to_account_profile());
                        if saved.as_ref().is_some_and(|saved| {
                            saved.name == profile.name && saved.handle == profile.handle
                        }) {
                            this.profile = Some(profile);
                            this.error = None;
                        } else {
                            this.error = Some("Deezer sign-in succeeded, but session could not be saved.".into());
                        }
                    }
                    Err(error) => this.error = Some(error.to_string()),
                }
                cx.notify();
            });
        })
        .detach();
    }

    pub fn sign_out(&mut self, cx: &mut Context<Self>) {
        self.error = None;
        match DeezerSession::clear(&self.paths) {
            Ok(()) => {
                self.profile = None;
                let client = self.client.clone();
                cx.spawn(async move |_, _| client.clear_session().await).detach();
            }
            Err(error) => self.error = Some(format!("Could not clear Deezer session: {error}")),
        }
        cx.notify();
    }
}

pub struct DeezerAuthGlobal(pub Entity<DeezerAuth>);

impl Global for DeezerAuthGlobal {}

pub fn init_deezer_auth(cx: &mut gpui::App, paths: CorePaths) -> Entity<DeezerAuth> {
    let auth = cx.new(|_| DeezerAuth::new(paths));
    cx.set_global(DeezerAuthGlobal(auth.clone()));
    auth
}

