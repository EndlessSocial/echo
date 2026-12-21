// config.js — Constants, server bootstrap, shared state
import { WebSocketServer } from 'ws';
import http from 'http';
import https from 'https';
import fs from 'fs';
import crypto from 'crypto';
import { URL } from 'url';
import mysql from 'mysql2/promise';
import { RateLimiter } from '../rate-limiter.js';
import { BotDetector } from '../bot-detector.js';
import { SpamScorer } from '../spam-scorer.js';
import { PowChallenge } from '../pow-challenge.js';
import {
  sanitizeId, sanitizeLogString, sanitizeString,
  parseBodyWithLimit, setCorsHeaders, setSecurityHeaders, isOriginAllowed,
  sendError, requireSecret, ALLOWED_ORIGINS,
} from '../gun-relay/security-utils.js';
import { validateWsMessage } from '../ws-validators.js';
import { validateMessage, validateHttpRequest, validateSearchQuery, KNOWN_WS_TYPES } from '../shared-validation/index.js';
import { verifyContentHash } from '../shared-validation/integrity.js';
import { verifySignature } from '../shared-validation/signatures.js';
import { verifyPoW as verifyHashcashPoW, POW_EXEMPT } from '../shared-validation/pow.js';
import { ReplayProtector } from '../shared-validation/replay.js';
import { ErrorCodes, makeError } from '../shared-validation/errors.js';

export const PORT = process.env.PORT || 8080;
export const DOMAIN = process.env.DOMAIN || 'https://endless.social';
export const FRONTEND_ORIGIN = process.env.FRONTEND_ORIGIN || 'https://endless.social';
export const JWT_SECRET = process.env.JWT_SECRET || crypto.randomBytes(32).toString('hex');
export const OAUTH_STATE_COOKIE = 'interpoll_oauth_state';

export const server = http.createServer();
export const WS_MAX_PAYLOAD = 262144; // 256KB
export const wss = new WebSocketServer({ server, maxPayload: WS_MAX_PAYLOAD });
export const clients = new Map();
export const rooms = new Map();
export const oauthStates = new Map();
export const sessions = new Map();
export const activeChatSessions = new Map();

export const rateLimiter = new RateLimiter();
export const botDetector = new BotDetector();
export const spamScorer = new SpamScorer();
export const powChallenge = new PowChallenge();
export const replayProtector = new ReplayProtector();

export const PENDING_VOTE_TTL_MS = 60_000;
export const PENDING_VOTE_CLEANUP_MS = 30_000;
export const MAX_PENDING_VOTE_RESERVATIONS = 10_000;
export const VOTE_RESERVATION_SECRET = process.env.VOTE_RESERVATION_SECRET || crypto.randomBytes(32).toString('hex');

export const OAUTH_STATE_TTL_MS = 10 * 60_000;

export const ALLOWED_BROADCAST_TYPES = new Set([
  'new-poll', 'new-block', 'new-event', 'request-sync', 'sync-response',
  'poll-updated', 'server-list', 'peer-addresses', 'rtc-offer', 'rtc-answer',
  'rtc-ice', 'snapshot-offer', 'snapshot-accept', 'snapshot-chunk',
  'snapshot-complete', 'snapshot-cancel',
]);
export const TRUST_ISSUER_DOMAINS = new Set(['endless.social']);

// Re-export shared deps so other modules can import from one place
export {
  fs, crypto, https, URL,
  sanitizeId, sanitizeLogString, sanitizeString,
  parseBodyWithLimit, setCorsHeaders, setSecurityHeaders, isOriginAllowed,
  sendError, requireSecret, ALLOWED_ORIGINS,
  validateWsMessage, validateHttpRequest, validateSearchQuery,
  verifyContentHash, verifySignature, verifyHashcashPoW, POW_EXEMPT,
  ErrorCodes, makeError,
};
