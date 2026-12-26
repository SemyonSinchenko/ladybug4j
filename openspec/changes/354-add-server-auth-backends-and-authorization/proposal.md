# Proposal

Draft stub from change 314 (2026-12-26): the minimal server authenticates against static users only.

## Why

A shared server needs the organisation's identities: directory users and groups, or tokens from an
identity provider, and rules for who may read which database and call which procedure.

## What Changes

- LDAP and Active Directory back-ends behind the Bolt plugin's `BoltAuthenticator`, probably through
  Spring Security's LDAP support, with connection pooling and timeouts.
- OIDC/JWT: Bolt `bearer` tokens validated against an issuer's keys (Spring Security resource
  server), with claim-to-role mapping.
- Hashed static passwords instead of plain text in the configuration.
- Authorization: roles allowed per database (once draft 355 serves several) and per connect-time
  procedure; the plugin's authenticator returns an identity the session keeps.
- Failed-login counting and back-off.

## Open questions

- Whether the Bolt plugin's authenticator contract returns an identity object (a plugin API change).

## Impact

`server`, the `bolt` authenticator contract.
