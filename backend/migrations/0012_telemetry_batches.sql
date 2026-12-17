CREATE TABLE "telemetry_batches" (
	"batch_id" uuid PRIMARY KEY NOT NULL,
	"created_at" timestamp with time zone DEFAULT now() NOT NULL
);
--> statement-breakpoint
CREATE INDEX "idx_telemetry_batches_created" ON "telemetry_batches" USING btree ("created_at");