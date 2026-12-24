import crypto from "node:crypto";
import {
  createNeonAuthClient,
  getCurrentUser,
  signUpWithEmail,
} from "./client.mjs";

async function main() {
  const client = createNeonAuthClient();

  const suffix = crypto.randomUUID().slice(0, 8);
  const email = `tomato-live-test-${suffix}@example.com`;
  const name = `Tomato Test User ${suffix}`;
  const password = `Tr!${crypto.randomBytes(12).toString("base64url")}9a`;

  console.log(`1. Signing up test user via @neon/auth: ${email}`);
  const signUpResult = await signUpWithEmail(client, { email, password, name });

  if (!signUpResult?.user?.id) {
    throw new Error("Sign-up did not return a user record");
  }

  console.log("   Sign-up succeeded:", {
    id: signUpResult.user.id,
    email: signUpResult.user.email,
    name: signUpResult.user.name,
    emailVerified: signUpResult.user.emailVerified,
  });

  console.log("2. Reading current user back via client.getSession()...");
  const currentUser = await getCurrentUser(client);

  if (!currentUser) {
    throw new Error("getSession() returned null — no active user session found");
  }

  if (currentUser.id !== signUpResult.user.id || currentUser.email !== email) {
    throw new Error(
      `Session mismatch: expected ${signUpResult.user.id} (${email}), got ${currentUser.id} (${currentUser.email})`
    );
  }

  console.log("   Current user verified via getSession():", {
    id: currentUser.id,
    email: currentUser.email,
    name: currentUser.name,
  });
}

main().catch((err) => {
  console.error("Verification failed:", err.message);
  process.exit(1);
});
