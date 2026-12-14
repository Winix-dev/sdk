const PRODUCTION_ENDPOINT = 'https://api-business.winix.online';

function validate(options) {
  if (!/^app_[0-7][0-9a-hjkmnp-tv-z]{25}$/.test(options.appId || '')) throw new Error('Winix appId must be the public app identifier shown in the Winix dashboard (app_ followed by 26 characters)');
  for (const legacy of ['endpoint', 'trackingEndpoint']) if (legacy in options) throw new Error(`Winix ${legacy} was removed: production needs no endpoint, and developmentEndpoint is the only override`);
  if (options.developmentEndpoint !== undefined && typeof options.developmentEndpoint !== 'string') throw new Error('Winix developmentEndpoint must be a string when set');
  for (const key of ['collectionEnabled', 'collectDeviceSignals', 'collectAndroidId']) if (options[key] !== undefined && typeof options[key] !== 'boolean') throw new Error(`Winix ${key} must be a boolean`);
  const url = new URL(options.developmentEndpoint ?? PRODUCTION_ENDPOINT);
  const local = ['localhost', '127.0.0.1', '10.0.2.2', '[::1]'].includes(url.hostname);
  const host = url.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  const onLink = host.endsWith('.local') || /^(10\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.)/.test(host) || /^(f[cd]|fe[89ab])[0-9a-f]*:/.test(host);
  if (onLink && !(options.allowLocalHttp && options.environment === 'development')) throw new Error('Winix endpoints on the local network trigger a system permission prompt; use them only in local development');
  if (url.username || url.password || url.search || url.hash || !(url.protocol === 'https:' || (url.protocol === 'http:' && local && options.allowLocalHttp && options.environment === 'development'))) {
    throw new Error('Winix requires HTTPS; local HTTP is available only for development');
  }
  if (options.trustedWinixCertificate && !/^[a-fA-F0-9]{64}$/.test(options.trustedWinixCertificate.replaceAll(':', ''))) throw new Error('Invalid Winix certificate digest');
  if (options.diagnosticsLevel !== undefined && !['auto', 'off', 'error', 'warn', 'info', 'debug'].includes(options.diagnosticsLevel)) throw new Error('Invalid Winix diagnostics level');
}

function androidManifest(manifest, options, packageName) {
  const application = manifest.application[0];
  application['meta-data'] ||= [];
  const entries = {
    APP_ID: options.appId,
    DEVELOPMENT_ENDPOINT: options.developmentEndpoint,
    ENVIRONMENT: options.environment || 'production',
    COLLECTION_ENABLED: options.collectionEnabled !== false,
    DEVICE_SIGNALS: options.collectDeviceSignals !== false,
    ANDROID_ID: options.collectAndroidId !== false,
    ADVERTISING_ID: Boolean(options.collectAdvertisingId),
    LOCAL_HTTP: Boolean(options.allowLocalHttp),
    AUTHORITY: options.winixAuthority || 'app.winix.attribution',
    CERTIFICATE: options.trustedWinixCertificate || undefined,
    DIAGNOSTICS: options.diagnosticsLevel || 'auto',
    REMOTE_DIAGNOSTICS: options.remoteDiagnostics !== false,
    LOCAL_LOGS: Boolean(options.localLogs),
  };
  for (const [key, value] of Object.entries(entries)) {
    const name = 'app.winix.' + key;
    if (value === undefined) {
      application['meta-data'] = application['meta-data'].filter(entry => entry.$['android:name'] !== name);
      continue;
    }
    const existing = application['meta-data'].find(entry => entry.$['android:name'] === name);
    const element = { $: { 'android:name': name, 'android:value': String(value) } };
    if (existing) existing.$ = element.$;
    else application['meta-data'].push(element);
  }
  application.$ ||= {};
  const cleartext = 'android:usesCleartextTraffic';
  const marker = application['meta-data'].findIndex(entry => entry.$['android:name'] === 'app.winix.CLEARTEXT_ADDED');
  if (options.environment === 'development' && options.allowLocalHttp) {
    if (application.$[cleartext] === undefined) {
      application.$[cleartext] = 'true';
      if (marker < 0) application['meta-data'].push({ $: { 'android:name': 'app.winix.CLEARTEXT_ADDED', 'android:value': 'true' } });
    }
  } else if (marker >= 0) {
    delete application.$[cleartext];
    application['meta-data'].splice(marker, 1);
  }
  const main = application.activity.find(activity => activity['intent-filter']?.some(filter => filter.action?.some(action => action.$['android:name'] === 'android.intent.action.MAIN')));
  if (!main) throw new Error('Winix: Android launcher activity not found');
  const scheme = 'wnx-' + packageName.toLowerCase().replaceAll('_', '-');
  main['intent-filter'] ||= [];
  if (!main['intent-filter'].some(filter => filter.data?.some(data => data.$['android:scheme'] === scheme))) {
    main['intent-filter'].push({
      action: [{ $: { 'android:name': 'android.intent.action.VIEW' } }],
      category: [{ $: { 'android:name': 'android.intent.category.DEFAULT' } }, { $: { 'android:name': 'android.intent.category.BROWSABLE' } }],
      data: [{ $: { 'android:scheme': scheme, 'android:host': 'm' } }],
    });
  }
  const authority = options.winixAuthority || 'app.winix.attribution';
  if (!['app.winix.attribution', 'app.winix.demo.attribution'].includes(authority)) {
    if (!options.winixPackageName) throw new Error('A custom Winix authority requires winixPackageName for package visibility');
    manifest.queries ||= [{}];
    const queries = manifest.queries[0];
    queries.package ||= [];
    if (!queries.package.some(entry => entry.$['android:name'] === options.winixPackageName)) queries.package.push({ $: { 'android:name': options.winixPackageName } });
  }
  return manifest;
}

function infoPlist(plist, options, bundleIdentifier) {
  plist.WinixAppID = options.appId;
  plist.CFBundleURLTypes ||= [];
  const scheme = 'wnx-' + bundleIdentifier.toLowerCase().replaceAll('_', '-');
  if (!plist.CFBundleURLTypes.some(entry => entry.CFBundleURLSchemes?.includes(scheme))) plist.CFBundleURLTypes.push({ CFBundleURLName: 'Winix', CFBundleURLSchemes: [scheme] });
  const transport = plist.NSAppTransportSecurity;
  const wanted = options.environment === 'development' && options.allowLocalHttp && transport?.NSAllowsArbitraryLoads !== true;
  if (wanted && transport?.NSAllowsLocalNetworking === undefined) {
    plist.NSAppTransportSecurity = { ...transport, NSAllowsLocalNetworking: true };
    plist.WinixAddedLocalNetworking = true;
  } else if (!wanted && plist.WinixAddedLocalNetworking) {
    const { NSAllowsLocalNetworking, ...rest } = transport || {};
    if (Object.keys(rest).length) plist.NSAppTransportSecurity = rest;
    else delete plist.NSAppTransportSecurity;
    delete plist.WinixAddedLocalNetworking;
  }
  return plist;
}

module.exports = { PRODUCTION_ENDPOINT, validate, androidManifest, infoPlist };
