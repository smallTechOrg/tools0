-- SMA-219: Trello comes from Zer0. tools0 borrows Trello's key and token per call and stores none, so the key and
-- token an earlier tools0 stored for a TRELLO source (source_credential.encrypted_secret) are deleted.
--
-- Only rows whose source is kind TRELLO are deleted. The TRELLO source row and its board selection
-- (source.config) stay: nothing references source_credential, and source_credential's foreign keys point at
-- source (no ON DELETE CASCADE), so deleting a credential cannot reach the source, its documents or its sync runs.
-- Other sources' credentials (Google, Linear, Grain, Gmail, Figma) are untouched. The table is shared, so it stays.

DELETE FROM source_credential c
USING source s
WHERE s.id = c.source_id
  AND s.tenant_id = c.tenant_id
  AND s.kind = 'TRELLO';
