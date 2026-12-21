# `sim-datalayer-broker`

Lightweight, zero-dependency Rust broker implementing `sim-transport/1`
(`docs/schema/sim-transport.schema.json`) for Android Simulator Wearable Data Layer and device bus
connections.

## Building & Testing

```sh
cargo test --manifest-path simulator/datalayer-broker/Cargo.toml
cargo build --release --manifest-path simulator/datalayer-broker/Cargo.toml
```

## Usage

```sh
# Loopback TCP (ephemeral port)
sim-datalayer-broker --tcp 127.0.0.1:0

# Multiple Unix domain sockets (e.g. separate sandboxed pooled jails)
sim-datalayer-broker --unix /tmp/phone-share/dl.sock --unix /tmp/watch-share/dl.sock

# Dynamic listener addition over stdin (`listen <path>` / `quit`)
sim-datalayer-broker --unix /tmp/phone-share/dl.sock --stdin-commands
```

Once bound, the broker prints a single `ready ...` line to stdout and exits cleanly (removing its
Unix socket files) when stdin reaches EOF or receives `quit`.
