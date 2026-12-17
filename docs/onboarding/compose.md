# Review 1 Compose orientation

The root [README](../../README.md) explains the `demo` and `full-test` profiles, environment preparation, migrations, and controlled demonstration paths. Read it before starting containers or interpreting a one-shot migration job that exits successfully.

The stack uses shared pre-production stores. Treat `.env` and generated keys as local secrets; verify the intended database endpoints before starting a profile. A Compose shutdown stops local containers but is not a database reset.

For a failed boot, check the profile, required configuration, migration job, service health, and internal URL in that order. Do not paste secret-bearing environment output into a ticket.
