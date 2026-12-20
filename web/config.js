// Firebase settings for the web companion.
//
// FIREBASE_CONFIG: paste the web app config from the Firebase console
// (Project settings -> Your apps -> Add app -> Web), e.g.
//   export const FIREBASE_CONFIG = { apiKey: "...", authDomain: "...", projectId: "...", appId: "..." };
// Leave it null to paste the config into the page instead; it's then saved in that browser.
// These values identify the project; they are not secrets.
export const FIREBASE_CONFIG = {
  apiKey: "AIzaSyCFKKyibrRiWPoJHQ3-4yn14uEw75ewjiY",
  authDomain: "gen-lang-client-0831085127.firebaseapp.com",
  projectId: "gen-lang-client-0831085127",
  storageBucket: "gen-lang-client-0831085127.firebasestorage.app",
  messagingSenderId: "707185044564",
  appId: "1:707185044564:web:74f56f64ac122422da91c1"
};

// The named Firestore database the Android app uses (app/src/main/res/values/firebase_applet_config.xml).
export const FIRESTORE_DATABASE_ID = "ai-studio-android-clipbrid-48197a4c-3e55-4b94-94f4-79563141dee7";
