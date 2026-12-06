# Protocol first: the control channel as a schema

**Status:** first slice. The control channel's commands and their arguments are a JSON Schema,
[`docs/schema/android-simulator-control.schema.json`](../schema/android-simulator-control.schema.json).
The command table in [`SIMULATOR.md`](../SIMULATOR.md) and the Python client's `sim.commands` are
generated from it, by [`scripts/control_protocol.py`](../../scripts/control_protocol.py).

## Why

The control channel is what every frontend speaks: `--control stdio`, the CLI's socket, the
service's websocket, the MCP bridge, the Python client, the desktop window. Until now its only
description was prose in a markdown table, so each client spelled the commands by hand, and nothing
noticed a renamed argument. The SDK described in the architecture discussion (frontends in other
languages, a browser build) starts from a protocol that a machine can read. The Java simulator
stays where it is. What it accepts is written down once, and clients are made from that.

## The schema

- `$defs/request`, `$defs/reply`, `$defs/event` are the envelope: `{"id","cmd","device"?,
  "settleMs"?, …arguments}`, `{"id","ok","result"|"error"}`, `{"event", …}`.
- `$defs/commands/<name>` is one command's arguments: `properties` (each with its documented
  `description`, `default` or `enum`), `required`, and `$ref: #/$defs/selector` for the commands that
  take a UI selector. Commands are open objects. An argument the schema doesn't list is still passed
  through, so the schema can lag the code without breaking a client.
- `description` and `x-arguments` are the table row's markdown. `x-docs-row` puts a command in another
  command's row (`stopService` in `startService`'s). `x-docs-rows` gives a command several rows
  (`browser`, per `--browser` mode).

The first version was seeded from the existing table: the argument names, `?` for optional, closed
value lists such as `` (`down` / `move` / `up`) `` as enums, and a literal in parentheses as the
default. `required` was set by hand only where the docs make an argument unconditional.

## What checks it

`clients/python/tests/test_commands.py`:

- the docs table and `commands.py` are what the generator makes from the schema now;
- the schema is valid JSON Schema 2020-12 and accepts a command, a reply and an event, and a command's
  required arguments are enforced;
- each command name is a string in the simulator's sources, a guard against a rename that the schema
  missed;
- a generated method sends its arguments under their protocol names.

## Next

- **Types.** The seeded arguments have no types. Add them per command, starting with the ones that
  clients use most (`tap`, `swipe`, `screenshot`, `hierarchy`, `wait`, `http`).
- **Replies and events.** Describe `result` per command and each event's fields, so clients get
  typed answers.
- **The other tables.** `SIMULATOR.md` has more command tables (watch, launcher, peers, App
  Functions). Bring them into the schema, and generate the MCP bridge's tool list from it.
- **The simulator checks it.** A debug flag that validates each request against the schema in
  `Session`, so an undocumented argument shows up in tests.
- **More clients.** A Kotlin client for the CLI and tests, and TypeScript for the service's pages
  (`displaylist.js`'s frames would use it too), generated the same way.
- **Fixtures.** `--state` sections are commands. The state schema's sections can then refer to
  `$defs/commands/<name>` instead of repeating them.
