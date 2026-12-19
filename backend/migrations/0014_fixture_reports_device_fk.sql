-- A report whose device is already gone (an account deletion that raced its insert) cannot be tied to one; drop it.
DELETE FROM "fixture_reports"
WHERE NOT EXISTS (SELECT 1 FROM "devices" WHERE "devices"."device_id" = "fixture_reports"."device_id");
--> statement-breakpoint
ALTER TABLE "fixture_reports" ADD CONSTRAINT "fixture_reports_device_id_devices_device_id_fk" FOREIGN KEY ("device_id") REFERENCES "public"."devices"("device_id") ON DELETE cascade ON UPDATE no action;
