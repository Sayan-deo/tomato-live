import { createAuthClient } from "@neon/auth";
import { BetterAuthVanillaAdapter } from "@neon/auth/vanilla/adapters";

/**
 * Creates a Neon Managed Better Auth client backed by @neon/auth.
 * Preserves session cookies via onRequest / onSuccess hooks when run outside a browser.
 */
export function createNeonAuthClient({
  baseUrl = process.env.NEON_AUTH_BASE_URL,
  origin = process.env.NEON_AUTH_ORIGIN || "http://localhost:8080",
} = {}) {
  if (!baseUrl) {
    throw new Error("NEON_AUTH_BASE_URL is required");
  }

  const cookieJar = new Map();

  const saveCookiesFromResponse = (response) => {
    if (!response?.headers) {
      return;
    }
    const setCookies =
      typeof response.headers.getSetCookie === "function"
        ? response.headers.getSetCookie()
        : [];

    for (const rawCookie of setCookies) {
      const pair = rawCookie.split(";")[0];
      const eqIdx = pair.indexOf("=");
      if (eqIdx > 0) {
        const name = pair.slice(0, eqIdx).trim();
        const value = pair.slice(eqIdx + 1).trim();
        if (value === "") {
          cookieJar.delete(name);
        } else {
          cookieJar.set(name, value);
        }
      }
    }
  };

  return createAuthClient(baseUrl, {
    adapter: BetterAuthVanillaAdapter({
      fetchOptions: {
        headers: {
          Origin: origin,
        },
        onRequest(context) {
          if (cookieJar.size > 0) {
            const cookieHeader = Array.from(cookieJar.entries())
              .map(([k, v]) => `${k}=${v}`)
              .join("; ");
            context.headers.set("cookie", cookieHeader);
          }
        },
        onSuccess(context) {
          saveCookiesFromResponse(context.response);
        },
      },
    }),
  });
}

export async function signUpWithEmail(client, { email, password, name }) {
  const { data, error } = await client.signUp.email({
    email,
    password,
    name,
  });

  if (error) {
    throw new Error(`Neon Auth sign-up failed: ${error.message || JSON.stringify(error)}`);
  }

  return data;
}

export async function signInWithEmail(client, { email, password }) {
  const { data, error } = await client.signIn.email({
    email,
    password,
  });

  if (error) {
    throw new Error(`Neon Auth sign-in failed: ${error.message || JSON.stringify(error)}`);
  }

  return data;
}

export async function getCurrentUser(client) {
  const { data, error } = await client.getSession();

  if (error) {
    throw new Error(`Neon Auth getSession failed: ${error.message || JSON.stringify(error)}`);
  }

  return data?.user ?? null;
}
