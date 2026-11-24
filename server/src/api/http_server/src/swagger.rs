use axum::{routing::get, Json, Router};
use serde::Serialize;
pub use utoipa::openapi::OpenApi;

#[derive(Clone, Serialize)]
pub struct Url {
    name: &'static str,
    url: &'static str,
}

impl Url {
    pub const fn new(name: &'static str, url: &'static str) -> Self {
        Self { name, url }
    }
}

pub type SwaggerEndpoint = (Url, OpenApi);

/// Serves each OpenAPI document as JSON at its URL, plus an index of all of them at `/docs`.
pub fn openapi_router<S>(endpoints: Vec<SwaggerEndpoint>) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    let index: Vec<Url> = endpoints.iter().map(|(url, _)| url.clone()).collect();
    endpoints
        .into_iter()
        .fold(Router::new(), |router, (url, openapi)| {
            router.route(url.url, get(move || async move { Json(openapi) }))
        })
        .route("/docs", get(move || async move { Json(index) }))
}

#[cfg(test)]
mod tests {
    use axum::body::{to_bytes, Body};
    use axum::http::{Request, StatusCode};
    use serde_json::{json, Value};
    use tower::ServiceExt;
    use utoipa::openapi::OpenApiBuilder;

    use super::*;

    async fn get_json(router: Router, uri: &str) -> Value {
        let resp = router
            .oneshot(Request::builder().uri(uri).body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        serde_json::from_slice(&to_bytes(resp.into_body(), usize::MAX).await.unwrap()).unwrap()
    }

    #[tokio::test]
    async fn serves_documents_and_index() {
        let router: Router = openapi_router(vec![(
            Url::new("Example", "/docs/example/openapi.json"),
            OpenApiBuilder::new().build(),
        )]);

        let doc = get_json(router.clone(), "/docs/example/openapi.json").await;
        assert_eq!(doc["openapi"], "3.0.3");

        let index = get_json(router, "/docs").await;
        assert_eq!(
            index,
            json!([{ "name": "Example", "url": "/docs/example/openapi.json" }])
        );
    }
}
