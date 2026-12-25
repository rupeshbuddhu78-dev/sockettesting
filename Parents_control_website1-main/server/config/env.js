'use strict';

const requiredInProduction = ['MONGODB_URI', 'JWT_SECRET', 'JWT_REFRESH_SECRET'];

function getEnv(key, fallback) {
    const val = process.env[key];
    if (val !== undefined && val !== '') return val;
    if (fallback !== undefined) return fallback;
    return '';
}

/**
 * jwt.sign() crashes the whole login flow when expiresIn is malformed
 * (e.g. "7d" with quotes, a stray space, or "undefined"). Accept only
 * plain seconds ("3600") or a valid timespan ("15m", "20h", "7d", "1w", "1y");
 * anything else falls back to a safe default.
 */
function safeJwtExpiry(raw, fallback) {
    if (raw === undefined || raw === null) return fallback;
    const val = String(raw).trim();
    if (/^\d+$/.test(val)) return Number(val);
    if (/^\d+(ms|s|m|h|d|w|y)$/i.test(val)) return val.toLowerCase();
    console.warn('[env] Invalid JWT expiry value', JSON.stringify(String(raw)), '— using fallback', fallback);
    return fallback;
}

function isProduction() {
    return process.env.NODE_ENV === 'production';
}

function validateRequired() {
    if (!isProduction()) return [];
    const missing = [];
    for (const key of requiredInProduction) {
        if (!process.env[key]) missing.push(key);
    }
    return missing;
}

module.exports = {
    PORT: getEnv('PORT', 3000),
    MONGODB_URI: getEnv('MONGODB_URI', ''),
    CLOUDINARY_CLOUD_NAME: getEnv('CLOUDINARY_CLOUD_NAME', getEnv('CLOUDINARY_NAME', '')),
    CLOUDINARY_API_KEY: getEnv('CLOUDINARY_API_KEY', getEnv('CLOUDINARY_KEY', '')),
    CLOUDINARY_API_SECRET: getEnv('CLOUDINARY_API_SECRET', getEnv('CLOUDINARY_SECRET', '')),

    // JWT
    JWT_SECRET: getEnv('JWT_SECRET', ''),
    JWT_REFRESH_SECRET: getEnv('JWT_REFRESH_SECRET', ''),
    JWT_ACCESS_EXPIRY: safeJwtExpiry(getEnv('JWT_ACCESS_EXPIRY', ''), '7d'),
    JWT_REFRESH_EXPIRY_DAYS: parseInt(getEnv('JWT_REFRESH_EXPIRY_DAYS', '30'), 10),

    // Admin seed
    ADMIN_EMAIL: getEnv('ADMIN_EMAIL', ''),
    ADMIN_PASSWORD: getEnv('ADMIN_PASSWORD', ''),
    ADMIN_NAME: getEnv('ADMIN_NAME', 'Admin'),

    // App
    APP_URL: getEnv('APP_URL', 'http://localhost:3000'),
    NODE_ENV: getEnv('NODE_ENV', 'development'),

    // Google OAuth
    GOOGLE_CLIENT_ID: getEnv('GOOGLE_CLIENT_ID', ''),
    GOOGLE_CLIENT_SECRET: getEnv('GOOGLE_CLIENT_SECRET', ''),

    // Google Apps Script for OTP emails
    GAS_EMAIL_URL: getEnv('GAS_EMAIL_URL', ''),
    GOOGLE_SCRIPT_URL: getEnv('GOOGLE_SCRIPT_URL', getEnv('GAS_EMAIL_URL', '')),

    // Cashfree
    CASHFREE_APP_ID: getEnv('CASHFREE_APP_ID', ''),
    CASHFREE_SECRET_KEY: getEnv('CASHFREE_SECRET_KEY', ''),
    CASHFREE_ENV: getEnv('CASHFREE_ENV', 'sandbox'), // sandbox or production
    CASHFREE_WEBHOOK_SECRET: getEnv('CASHFREE_WEBHOOK_SECRET', ''),
    // Optional backup channel; browser server-side verification remains primary.
    CASHFREE_WEBHOOK_ENABLED: getEnv('CASHFREE_WEBHOOK_ENABLED', 'false'),
    CASHFREE_API_VERSION: getEnv('CASHFREE_API_VERSION', '2022-09-01'),

    // Helpers
    isProduction,
    validateRequired,
};
