use std::io::{self, Read};

pub struct HttpResponse {
    pub status: u16,
    pub content_encoding: Option<String>,
    pub content_range: Option<String>,
    pub content_length: Option<String>,
    pub body: Box<dyn Read>,
}

pub trait HttpClient {
    fn get(&self, url: &str, headers: &[(&str, &str)]) -> io::Result<HttpResponse>;
}

impl HttpClient for ureq::Agent {
    fn get(&self, url: &str, headers: &[(&str, &str)]) -> io::Result<HttpResponse> {
        let mut request = self.get(url);
        for (name, value) in headers {
            request = request.header(*name, *value);
        }
        let response = match request.call() {
            Ok(response) => response,
            Err(ureq::Error::StatusCode(status)) => {
                return Ok(HttpResponse {
                    status,
                    content_encoding: None,
                    content_range: None,
                    content_length: None,
                    body: Box::new(io::empty()),
                });
            }
            Err(error) => return Err(io::Error::other(error)),
        };
        let header = |name| {
            response
                .headers()
                .get(name)
                .map(|value| String::from_utf8_lossy(value.as_bytes()).into_owned())
        };
        Ok(HttpResponse {
            status: response.status().as_u16(),
            content_encoding: header("Content-Encoding"),
            content_range: header("Content-Range"),
            content_length: header("Content-Length"),
            body: Box::new(response.into_body().into_reader()),
        })
    }
}
