//! Re-export of `sonata_core::providers::catalog::CatalogSession` for Linux runtime callers.
//!
//! `CatalogSession` lives in `sonata-core::providers::catalog` so `sonata-desktop`, `sonata-tui`,
//! and `sonata-android` share one unified multi-provider adapter seam and strict provider isolation.

pub use sonata_core::providers::catalog::{
    provider_from_catalog_id, CatalogAdapters, CatalogProviderAdapter, CatalogSession,
};
