# Pairs an unauthenticated browser with an explicitly approving signed-in user

Generated from first-line comments by `scripts/update_agents_file_index.py`. Do not edit below the heading.

- `devicelogin.go`: Browser device login HTTP handlers: start, poll, lookup, approve, Host session issuance, audit events
- `devicelogin_test.go`: Tests device login decisions, abuse budgets, expiry, and host session boundaries.
- `engine.go`: Browser pairing storage, approval proofs, and bounded abuse budgets.
