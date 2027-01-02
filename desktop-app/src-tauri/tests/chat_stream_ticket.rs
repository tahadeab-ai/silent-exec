//! Synthetic tests compile the production parser and ticket state machine.
//! Transport qualification fixture remains isolated from the Tauri app.
#[path = "../src/chat_stream_parser.rs"]
mod chat_stream_parser;
#[path = "../src/chat_request_ticket.rs"]
mod chat_request_ticket;
#[path = "fixtures/chat_owned_transport.rs"]
mod chat_owned_transport;
