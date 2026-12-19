-- An id recorded before the payload was cannot be compared with a retry; no released app sends batch ids.
DELETE FROM "telemetry_batches";
--> statement-breakpoint
ALTER TABLE "telemetry_batches" ADD COLUMN "payload_hash" varchar(64) NOT NULL;
