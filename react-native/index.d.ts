export interface WinixOptions {
  developmentEndpoint?: string;
  environment?: 'development' | 'production';
  collectionEnabled?: boolean;
  collectDeviceSignals?: boolean;
  collectAndroidId?: boolean;
  collectAdvertisingId?: boolean;
  allowLocalHttp?: boolean;
  winixAuthority?: string;
  winixPackageName?: string;
  trustedWinixCertificate?: string;
  diagnosticsLevel?: 'auto' | 'off' | 'error' | 'warn' | 'info' | 'debug';
  remoteDiagnostics?: boolean;
  localLogs?: boolean;
  developmentTrackingEndpoint?: string;
}

export type JSONValue = string | number | boolean | null | JSONValue[] | { [key: string]: JSONValue };
export interface TrackResult { accepted: boolean; eventId?: string; reason?: string }
export interface Diagnostics {
  enabled: boolean;
  installationId?: string;
  queued: number;
  queueBytes: number;
  rejected: number;
  expired: number;
  lastHttpStatus?: number;
  lastError?: string;
  attributionStatus?: string;
  attributionMethod?: string;
  sources: Record<string, string>;
  diagnosticsQueued?: number;
  diagnosticsDropped?: number;
  diagnosticsRemote?: boolean;
}

export function isAvailable(): boolean;
export function initialize(appId: string, options?: WinixOptions): Promise<boolean>;
export function track(name: string, properties?: Record<string, JSONValue>): Promise<TrackResult>;
export function handleLink(url: string): Promise<boolean>;
export function flush(): Promise<void>;
export function setCollectionEnabled(enabled: boolean): Promise<void>;
export function deleteLocalData(): Promise<void>;
export function diagnostics(): Promise<Diagnostics>;
