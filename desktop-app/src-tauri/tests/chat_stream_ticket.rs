//! Test-only parser and ticket fixtures. No runtime transport, production
//! command registration, persistence, provider or native GUI execution.
#[path = "fixtures/chat_stream_parser.rs"]
mod chat_stream_parser;
#[path = "fixtures/chat_request_ticket.rs"]
mod chat_request_ticket;
#[path = "fixtures/chat_owned_transport.rs"]
mod chat_owned_transport;
