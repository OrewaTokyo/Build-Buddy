# Build Buddy 1.3

Zip in, APK out. Build Buddy is an Android app that sends a project zip to your GitHub repository, watches the GitHub Actions build and brings the result back to your phone. No computer or Android Studio needed.

## Features

**Push and build**
- Pick a zip, or share one to the app
- Push to the default branch or another branch
- Zip check for an extra top folder, possible secret files and large size (40 MB limit)

**Watch the build**
- Keeps watching in the background and notifies you of the result
- Shows error lines, with copy and share
- Cancel a build or re-run failed jobs
- Re-runs once after a temporary download error (can be turned off)

**History and downloads**
- Recent runs with All, Passed and Failed filters
- Install APKs, or save any build file (APK, EXE and others)
- Before installing, shows whether an APK is new, an update or needs an uninstall

**Files**
- Upload any file to a folder you choose, with a warning before replacing
- Browse, edit and delete repository files
- Write your own commit message
- Start a manual workflow from the app

**Repo setup**
- Adds `unzip.yml` and `build.yml` to an Android project with an `app/` folder

## Security
- New connections accept fine-grained tokens only
- The token is encrypted with Android Keystore and sent only to `api.github.com`
- Optional app lock and screenshot blocking
- No app data backup, no unencrypted traffic, not debuggable

## Requirements
- Android 8.0 or newer
- A GitHub fine-grained token for only the repositories you need:
  - Contents: read and write
  - Actions: read and write
  - Workflows: read and write (only for repo setup)

## Getting started
1. Install the APK. Android may ask you to allow installs from your browser.
2. Open **Settings** in the app and add your token.
3. On **Build**, choose a repository and a zip, then tap **Push and build**.

The repository needs a workflow that extracts the zip and starts the build. Repo setup adds one.

## Known limits
- Extracting a zip adds and replaces files but does not delete old ones
- The repository list shows up to 100 repositories
- The APK check only sees installed apps that have a home screen icon
- Force-stopping the app stops build watching
