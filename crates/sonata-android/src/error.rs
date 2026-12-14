//! Typed, redacted UniFFI error variants for `sonata-android`.
//!
//! 1. **Error Taxonomy**: Maps `sonata_core::error::CoreError` and `anyhow::Error` into
//!    `SonataAndroidError` variants safe to cross the Kotlin FFI boundary.

use sonata_core::error::CoreError;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SonataAndroidError {
    #[error("{reason}")]
    AuthRequired { reason: String },

    #[error("{reason}")]
    RateLimited {
        retry_after_secs: Option<u64>,
        reason: String,
    },

    #[error("{reason}")]
    Offline { reason: String },

    #[error("{reason}")]
    Timeout { reason: String },

    #[error("{reason}")]
    Cancelled { reason: String },

    #[error("{reason}")]
    NotFound { reason: String },

    #[error("{reason}")]
    InvalidResponse { provider: String, reason: String },

    #[error("{reason}")]
    Cache { reason: String },

    #[error("{reason}")]
    Io { reason: String },

    #[error("{reason}")]
    Internal { reason: String },
}

impl From<CoreError> for SonataAndroidError {
    fn from(err: CoreError) -> Self {
        match err {
            CoreError::AuthRequired { detail } => Self::AuthRequired { reason: detail },
            CoreError::RateLimited {
                retry_after,
                detail,
            } => Self::RateLimited {
                retry_after_secs: retry_after.map(|d| d.as_secs()),
                reason: detail,
            },
            CoreError::Offline { detail } => Self::Offline { reason: detail },
            CoreError::Timeout { detail } => Self::Timeout { reason: detail },
            CoreError::Cancelled { detail } => Self::Cancelled { reason: detail },
            CoreError::NotFound { detail } => Self::NotFound { reason: detail },
            CoreError::InvalidResponse { provider, detail } => Self::InvalidResponse {
                provider,
                reason: detail,
            },
            CoreError::ExternalTool { detail, .. } | CoreError::Internal { detail } => {
                Self::Internal { reason: detail }
            }
            CoreError::Cache { detail } => Self::Cache { reason: detail },
            CoreError::Io { detail } => Self::Io { reason: detail },
        }
    }
}

impl From<anyhow::Error> for SonataAndroidError {
    fn from(err: anyhow::Error) -> Self {
        Self::from(CoreError::classify_anyhow(&err))
    }
}
