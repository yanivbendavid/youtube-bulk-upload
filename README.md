# YouTube Bulk Upload

An Android app (Android 10 and later) that uploads several videos from your phone to YouTube in one tap. Videos go straight from the phone to YouTube, with no server in between.

- Pick several videos at once and edit each title
- Set visibility, description and the "made for kids" flag once for the whole batch
- Uploads run in the background and resume from the same point after a lost connection
- Optionally delete videos from the phone, one by one or all together, only after YouTube has finished processing them
- When a daily limit is reached, shows when it ends: the exact time for the API quota, an estimate for YouTube's own channel limit

The app's interface is in Hebrew.

Sign-in goes through Google Play services. The app never sees your password, and this repository contains no keys or secrets.

> There is no prebuilt APK here. Google sign-in is tied to the signing key and to a Google Cloud project, so you build the app with your own key and do the setup below in your own account.

## Build

You need JDK 21 and Android SDK 36.

1. Create a signing key:
   ```
   keytool -genkeypair -keystore signing.jks -alias own -keyalg RSA -keysize 3072 -validity 20000
   ```
2. Create a `keystore.properties` file:
   ```
   storeFile=signing.jks
   password=...
   alias=own
   ```
3. Build:
   ```
   ./gradlew testDebugUnitTest assembleRelease
   ```

The APK is written to `app/build/outputs/apk/release/`.

Both signing files are ignored by git. Keep them private and backed up: without them you cannot build an update that installs over your existing copy.

## One-time Google Cloud setup

1. Open the [Google Cloud console](https://console.cloud.google.com) with the Google account that owns your channel, and create a project.
2. Under **APIs & Services > Library**, find **YouTube Data API v3** and click **Enable**.
3. Open **Google Auth Platform**, click **Get started** and fill in the details. Under **Audience**:
   - If **Personal** is offered, you can choose it: there is no warning screen and sign-in does not expire. It works only with the account that created the project, and the choice cannot be changed later.
   - Otherwise choose **External** and then click **Publish app**. While the app is in **Testing**, you must add yourself as a test user and sign in again every 7 days.
4. Under **Clients > Create client**, choose **Android** and enter:
   - Package name: `app.bulkupload`
   - SHA-1: the fingerprint of your signing key. The app shows it before you sign in, through the link below the sign-in button. You can also run `keytool -list -v -keystore signing.jks`.
5. Install your APK, sign in and grant all the requested permissions. If Google warns that the app is not verified, choose **Advanced > Go to app**.
