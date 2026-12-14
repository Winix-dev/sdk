function validJSON(value, depth = 0, budget = { nodes: 2048, bytes: 8192 }) {
  if (depth > 4 || --budget.nodes < 0 || budget.bytes < 0) return false;
  if (value === null || typeof value === 'boolean') return true;
  if (typeof value === 'number') return Number.isFinite(value);
  if (typeof value === 'string') return value.length <= 2048 && (budget.bytes -= value.length) >= 0;
  if (Array.isArray(value)) return value.length <= 50 && value.every(item => validJSON(item, depth + 1, budget));
  if (typeof value !== 'object' || ![Object.prototype, null].includes(Object.getPrototypeOf(value))) return false;
  const entries = Object.entries(value);
  return entries.length <= 50 && entries.every(([key, item]) => /^[A-Za-z][A-Za-z0-9_]{0,63}$/.test(key) && !key.startsWith('winix_') && (budget.bytes -= key.length) >= 0 && validJSON(item, depth + 1, budget));
}

function plainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value) && [Object.prototype, null].includes(Object.getPrototypeOf(value));
}

const BOOLEAN_OPTIONS = ['collectionEnabled', 'collectDeviceSignals', 'collectAndroidId', 'collectAdvertisingId', 'allowLocalHttp', 'remoteDiagnostics', 'localLogs'];
const TEXT_OPTIONS = ['developmentEndpoint', 'environment', 'winixAuthority', 'trustedWinixCertificate', 'diagnosticsLevel', 'developmentTrackingEndpoint'];

function checkedOptions(options) {
  const settings = options ?? {};
  if (!plainObject(settings)) throw new TypeError('Winix options must be a plain object');
  for (const legacy of ['endpoint', 'trackingEndpoint']) if (legacy in settings) throw new TypeError(`Winix option ${legacy} was removed: production needs no endpoint, and developmentEndpoint is the only override`);
  for (const key of BOOLEAN_OPTIONS) if (settings[key] !== undefined && typeof settings[key] !== 'boolean') throw new TypeError(`Winix option ${key} must be a boolean`);
  for (const key of TEXT_OPTIONS) if (settings[key] !== undefined && typeof settings[key] !== 'string') throw new TypeError(`Winix option ${key} must be a string`);
  return settings;
}

function createWinix(resolveNative, linking) {
  let subscription;
  const native = () => {
    const module = resolveNative();
    if (!module) {
      const error = new Error('Winix needs a native development build; the module is unavailable.');
      error.code = 'WINIX_NATIVE_UNAVAILABLE';
      throw error;
    }
    return module;
  };

  return Object.freeze({
    isAvailable: () => Boolean(resolveNative()),
    async initialize(appId, options) {
      if (typeof appId !== 'string') throw new TypeError('Winix appId must be a string');
      const settings = checkedOptions(options);
      const module = native();
      const initialized = await module.initialize({ ...settings, appId });
      if (!initialized) throw new Error('WINIX_CONFIGURATION_REJECTED');
      if (linking && !subscription) {
        subscription = linking.addEventListener('url', event => {
          const url = event && event.url;
          if (typeof url !== 'string' || url.length > 2048) return;
          try {
            Promise.resolve(module.handleLink(url)).catch(() => {});
          } catch {}
        });
        const initial = await Promise.resolve().then(() => linking.getInitialURL()).catch(() => null);
        if (typeof initial === 'string' && initial.length > 0 && initial.length <= 2048) await Promise.resolve().then(() => module.handleLink(initial)).catch(() => false);
      }
      return true;
    },
    async track(name, properties = {}) {
      if (typeof name !== 'string' || !/^[a-z][a-z0-9_]{0,63}$/.test(name) || !plainObject(properties) || !validJSON(properties)) return { accepted: false, reason: 'invalid_event' };
      return native().track(name, properties);
    },
    async handleLink(url) {
      if (typeof url !== 'string' || url.length > 2048) return false;
      return native().handleLink(url);
    },
    async flush() {
      return native().flush();
    },
    async setCollectionEnabled(enabled) {
      if (typeof enabled !== 'boolean') throw new TypeError('setCollectionEnabled expects a boolean');
      return native().setCollectionEnabled(enabled);
    },
    async deleteLocalData() {
      return native().deleteLocalData();
    },
    async diagnostics() {
      return native().diagnostics();
    },
  });
}

module.exports = { createWinix };
