CREATE TABLE "parser_bundle_revision" (
	"singleton" boolean PRIMARY KEY DEFAULT true NOT NULL,
	"revision" integer NOT NULL
);
--> statement-breakpoint
-- Start at the version the bundle carried until now (the highest spec_version, at least 1), so an
-- app holding that bundle takes the next change.
INSERT INTO "parser_bundle_revision" ("singleton", "revision")
SELECT true, GREATEST(1, COALESCE(MAX("spec_version"), 0)) FROM "parser_configs";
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
