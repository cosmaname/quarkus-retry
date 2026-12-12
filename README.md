# quarkus-retry

A minimal Quarkus HTTP pass-through API. Every incoming path and Camel
HTTP-supported method is forwarded to a configured backend, including the
query string, request body, and
end-to-end headers. The backend's status, response body, and end-to-end headers
are returned to the caller. Connection-specific headers are not forwarded.
The outbound call runs in a Camel HTTP route; it retries I/O failures once
for GET requests using `onException`. Other methods are not retried. Backend
HTTP error responses pass through unchanged. An unrecovered connection or
timeout failure returns HTTP 502.

Requires Java 17+ and Maven. Start the backend separately, then run:

```sh
BACKEND_URL=http://localhost:9000 mvn quarkus:dev
```

The backend defaults to `http://localhost:9000` when `BACKEND_URL` is unset.
For example, a request to `http://localhost:8080/items?q=one` is sent to
`http://localhost:9000/items?q=one`. An optional path in `BACKEND_URL` is
prepended to the incoming path. Requests and responses are buffered in memory;
this skeleton is not intended for streaming large payloads or WebSockets.
`BACKEND_REQUEST_TIMEOUT` controls the backend response timeout (default `3s`).
GET requests can reach the backend twice if the first attempt fails.

Run integration tests with `mvn test`. The test backend randomly delays one
response per test run; use `mvn test -Dtest.backend.delay=true` to force the
timeout-and-retry case, or `false` to skip it.
