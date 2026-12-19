-- otp_send_counts started empty, so the hour of the deploy counted only sends from then on. Start it at the codes this
-- hour already sent (rows account deletion removed are not counted); never lower a count already there.
INSERT INTO "otp_send_counts" ("hour", "sends")
SELECT date_trunc('hour', now()), count(*)::int FROM "otp_codes" WHERE "created_at" >= date_trunc('hour', now())
HAVING count(*) > 0
ON CONFLICT ("hour") DO UPDATE SET "sends" = GREATEST("otp_send_counts"."sends", EXCLUDED."sends");
