# Winix SDK for React Native and Expo

Passive install attribution and event delivery for apps that run campaigns on Winix Business. This package wraps the native Winix Kotlin and Swift SDKs. Events are stored on the device before delivery; the Winix server decides attribution.

The SDK displays no UI, requests no runtime permission, and opens no other app.

## Requirements

- React Native 0.76 or newer, Android API 26 or newer, iOS 15.1 or newer.
- Expo: a native build (development build or EAS). Expo Go does not include native modules; `isAvailable()` returns `false` there.
- The public app ID shown in your Winix Business dashboard (`app_` followed by 26 characters), with your Android package name and iOS bundle identifier registered for that app. Never put a Winix secret key (`wnx_sk_...`) in your app.

## Install

```sh
npm install @winix/sdk
```

With Expo, add the plugin to your app configuration, then rebuild the native app:

```json
"plugins": [["@winix/sdk", { "appId": "YOUR_PUBLIC_APP_ID" }]]
```

The plugin registers your Winix link scheme on Android and iOS and starts the SDK at launch on Android.

## Use

```javascript
import * as Winix from '@winix/sdk';

await Winix.initialize('YOUR_PUBLIC_APP_ID');
await Winix.track('account_created');
```

The app ID is the only required setting. Collection is on by default, and data goes to the Winix production service, whose address is fixed in the SDK. Use `{ environment: 'development' }` while you test with a debug build; a release build always sends production data. Pass the same options to the Expo plugin and to `initialize`.

If your app must ask the user before collecting data, set `collectionEnabled: false` in both, then call `Winix.setCollectionEnabled(true)` once the user agrees. The choice is kept across launches. `Winix.deleteLocalData()` deletes what the SDK stores on the device.

The package forwards Winix links to the native SDK by itself. With Expo Router, keep Winix links away from your routes by adding `app/+native-intent.tsx`:

```javascript
export { redirectSystemPath } from '@winix/sdk/native-intent';
```

If you already have a `+native-intent` file, call `isWinixLink(path)` from the same module and return your home route for Winix links.

The full integration guide for your app, with your app ID and link scheme filled in, is in your Winix Business dashboard. Privacy disclosures for the app stores are listed at https://github.com/winix-dev/winix-sdk#privacy-disclosures.

## License

Proprietary software of Winix LLC, licensed to Winix Business customers under the Winix Attribution SDK License (`LICENSE`). You may integrate it into your own apps and use it only with the Winix services. Do not use it in apps primarily directed at children, and do not send directly identifying or sensitive data in events.

Contact: contact@winix.co
