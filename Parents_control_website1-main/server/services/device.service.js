'use strict';

/** Device is Online only if last child status ping within this window (ms). */
const ONLINE_WINDOW_MS = 60000;


/**
 * In-memory device registry (status + pending commands).
 * Survives within a single Node process; multi-instance deploys need Redis.
 */

const devices = new Map(); // deviceId -> device object
const commands = new Map(); // deviceId -> command string

function normalizeId(id) {
    return String(id || '').trim().toUpperCase();
}

function getDevice(id) {
    id = normalizeId(id);
    if (!id) return null;
    return devices.get(id) || null;
}

function setDevice(id, patch) {
    id = normalizeId(id);
    if (!id) return null;
    const prev = devices.get(id) || { deviceId: id, lastSeen: 0, isOnline: false };
    const next = { ...prev, ...patch, deviceId: id };
    if (typeof next.lastSeen === 'number' && next.lastSeen > 0) {
        const age = Date.now() - next.lastSeen;
        next.isOnline = age >= 0 && age < ONLINE_WINDOW_MS;
    }
    devices.set(id, next);
    return next;
}

function getDeviceStatus(id) {
    id = normalizeId(id);
    // serverTime lets parent browsers compute freshness even when their local
    // clock is wrong (skew): lastSeen is generated with the SERVER clock, so the
    // browser must compare it against serverTime, not its own Date.now().
    const serverTime = Date.now();
    const d = devices.get(id);
    if (!d) {
        return {
            id: id,
            deviceId: id,
            isOnline: false,
            lastSeen: 0,
            serverTime,
            exists: false,
            battery: 0,
            charging: false,
            model: null,
            version: '--',
        };
    }
    const age = d.lastSeen ? serverTime - Number(d.lastSeen) : Infinity;
    const isOnline = age >= 0 && age < ONLINE_WINDOW_MS;
    return {
        id: id,
        deviceId: id,
        isOnline: !!isOnline,
        lastSeen: d.lastSeen || 0,
        serverTime,
        battery: d.battery != null ? d.battery : 0,
        charging: !!d.charging,
        model: d.model || 'Unknown',
        version: d.version || d.androidVersion || '--',
        androidVersion: d.androidVersion || d.version || '--',
        network: d.network || null,
        lat: d.lat || 0,
        lon: d.lon || 0,
        exists: true,
        ...d,
        id: id,
        deviceId: id,
        isOnline: !!isOnline,
        serverTime,
    };
}

function getAllDevices() {
    const out = [];
    for (const [id, d] of devices.entries()) {
        out.push(getDeviceStatus(id));
    }
    return out;
}

function setCommand(id, command) {
    id = normalizeId(id);
    if (!id) return;
    commands.set(id, command);
}

function consumeCommand(id) {
    id = normalizeId(id);
    if (!commands.has(id)) return null;
    const cmd = commands.get(id);
    commands.delete(id);
    return cmd;
}


function removeDevice(id) {
    id = normalizeId(id);
    if (!id) return;
    devices.delete(id);
    commands.delete(id);
}

module.exports = {
    removeDevice,
    getDevice,
    setDevice,
    getDeviceStatus,
    getAllDevices,
    setCommand,
    consumeCommand,
    ONLINE_WINDOW_MS,
};
