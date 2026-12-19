-- Writes to parser_configs wait from here until the migration commits (drizzle applies every pending migration in one
-- transaction), so no change lands between reading the highest spec_version below and installing the trigger that
-- counts changes. Reads go on, so the running server keeps serving its bundle meanwhile.
LOCK TABLE "parser_configs" IN SHARE ROW EXCLUSIVE MODE;
--> statement-breakpoint
CREATE TABLE "parser_bundle_revision" (
	"singleton" boolean PRIMARY KEY DEFAULT true NOT NULL,
	"revision" integer NOT NULL
);
--> statement-breakpoint
-- Start strictly above any version an installed app can hold. Bundles carried the highest spec_version until now, and a
-- row removed or lowered since may have carried more than any row still shows, so the start is the highest spec_version
-- left plus 1,000, far above the hand-numbered spec versions (1 at launch). Confirm it on deploy day (backend/README.md).
INSERT INTO "parser_bundle_revision" ("singleton", "revision")
SELECT true, GREATEST(COALESCE(MAX("spec_version"), 0), 0) + 1000 FROM "parser_configs";
--> statement-breakpoint
CREATE FUNCTION "bump_parser_bundle_revision"() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
	UPDATE "parser_bundle_revision" SET "revision" = "revision" + 1;
	RETURN NULL;
END
$$;
--> statement-breakpoint
CREATE TRIGGER "parser_configs_bump_bundle_revision"
AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON "parser_configs"
FOR EACH STATEMENT EXECUTE FUNCTION "bump_parser_bundle_revision"();
