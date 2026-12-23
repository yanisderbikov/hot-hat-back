-- One-time delegation to the existing registered account. No email-based login rule.
ALTER TABLE v2.account_role DROP CONSTRAINT ck_account_role_role;
ALTER TABLE v2.account_role ADD CONSTRAINT ck_account_role_role CHECK (role IN ('ADMIN','OWNER','DELEGATE'));
INSERT INTO v2.account_role(player_id,role,granted_by)
SELECT a.player_id,r.role,(SELECT player_id FROM v2.account_role WHERE role='OWNER')
FROM v2.user_account a CROSS JOIN (VALUES ('ADMIN'),('DELEGATE')) r(role)
WHERE a.kind='member' AND a.password_hash IS NOT NULL
  AND encode(sha256(convert_to(lower(a.email),'UTF8')),'hex')='6ba3b9bdcd6a810d16ce03194db3f3c49d8274c17cd61175ca0536e35c06f02c'
ON CONFLICT DO NOTHING;

CREATE TABLE v2.video_segment(
 id varchar(48) PRIMARY KEY,
 video_id varchar(11) NOT NULL,
 start_ms integer NOT NULL CHECK(start_ms BETWEEN 0 AND 7200000),
 duration_ms integer NOT NULL CHECK(duration_ms BETWEEN 400 AND 10000),
 title varchar(72) NOT NULL,
 author varchar(160) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(video_id,start_ms,duration_ms)
);
CREATE INDEX video_segment_recent ON v2.video_segment(created_at DESC);
CREATE INDEX video_segment_author ON v2.video_segment(author,created_at DESC);
CREATE TABLE v2.segment_pick(
 uid varchar(160) NOT NULL,
 segment_id varchar(48) NOT NULL REFERENCES v2.video_segment ON DELETE CASCADE,
 alias varchar(72) NOT NULL,
 added_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(uid,segment_id)
);
