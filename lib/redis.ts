import { Redis } from "@upstash/redis";

// Reads UPSTASH_REDIS_REST_URL and UPSTASH_REDIS_REST_TOKEN from the environment
// (with automatic fallback to KV_REST_API_URL / KV_REST_API_TOKEN).
export const redis = Redis.fromEnv();
