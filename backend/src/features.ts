/**
 * Routers the Android 0.3.x app does not call: statement imports (`ENABLE_IMPORTS`), Play billing
 * and its purchase notifications (`ENABLE_BILLING`), and referrals with their partner admin
 * (`ENABLE_REFERRALS`). Each is mounted only when its variable is exactly "true", so an unset or
 * mistyped variable leaves the routes answering 404.
 */
export interface Features {
  imports: boolean;
  billing: boolean;
  referrals: boolean;
}

export function featuresFromEnv(env: NodeJS.ProcessEnv = process.env): Features {
  return {
    imports: env.ENABLE_IMPORTS === "true",
    billing: env.ENABLE_BILLING === "true",
    referrals: env.ENABLE_REFERRALS === "true",
  };
}
