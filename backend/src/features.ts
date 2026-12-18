/**
 * Routers the Android 0.3.x app does not call: statement imports (`ENABLE_IMPORTS`), Play billing
 * and its purchase notifications (`ENABLE_BILLING`), referrals with their partner admin
 * (`ENABLE_REFERRALS`), and "Ask Kompara" (`ENABLE_ASK`). Each is mounted only when its variable is
 * exactly "true", so an unset or mistyped variable leaves the routes answering 404.
 */
export interface Features {
  imports: boolean;
  billing: boolean;
  referrals: boolean;
  ask: boolean;
}

export function featuresFromEnv(env: NodeJS.ProcessEnv = process.env): Features {
  return {
    imports: env.ENABLE_IMPORTS === "true",
    billing: env.ENABLE_BILLING === "true",
    referrals: env.ENABLE_REFERRALS === "true",
    ask: env.ENABLE_ASK === "true",
  };
}
