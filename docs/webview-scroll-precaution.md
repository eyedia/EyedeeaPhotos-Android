# WebView scroll precaution

The Android phone app loads the Eyedeea Photos web UI inside a `WebView`. That `WebView` sits inside `WebViewSwipeRefreshLayout` for pull-to-refresh. Browser testing does not exercise this wrapper, so a layout or scroll change can look correct in Chrome and still break the native app.

This has already happened more than once. Treat any change to page height, overflow, touch handling, or inner scrollers as an Android change as well.

## What goes wrong

Pull-to-refresh asks `canChildScrollUp()` before it steals a downward finger swipe. That swipe is also how the user scrolls back up.

`WebView.scrollY` and `WebView.canScrollVertically(-1)` only see the WebView document. They stay at `0` when the page is locked to the viewport and the real scroll lives in an inner pane such as `.library-mobile-scroll` or `overflow-y-auto`.

When that happens:

1. The user can still scroll down, because pull-to-refresh ignores upward finger movement.
2. The user cannot scroll up, because pull-to-refresh treats the page as already at the top and intercepts the gesture.

A mobile browser has no `SwipeRefreshLayout`, so the same page can scroll both ways there.

Typical web changes that trigger this:

- Locking `/library` or another route to `h-dvh` / `100dvh` with `overflow: hidden`
- Moving scroll from `window` / `document` into an inner `overflow-y-auto` pane
- Adding `overscroll-behavior`, `touch-action`, or nested overflow containers
- Changing Simple Mode / native mobile layout, Library tabs, album grids, People, Search, modals, or the photo viewer

## Precautions for every related change

Do these checks whenever Cloud web or Android code touches scrolling, overflow, viewport height, touch gestures, the JS bridge, or `SwipeRefreshLayout`.

1. Keep the native scroll bridge working.
   - `MainActivity.injectNativeScrollHook()` must still run after page load and after WebView restore.
   - The page must keep calling `EyedeeaPhotosNativeBridge.setContentCanScrollUp(...)`.
   - `WebViewSwipeRefreshLayout.canChildScrollUp()` must keep honoring `contentCanScrollUp`, not only `webView.scrollY`.

2. If a new inner scroller is added, make sure the hook can see it.
   - Prefer an existing class the hook already watches: `.library-mobile-scroll`, `.overflow-y-auto`, `.overflow-auto`, `.overflow-y-scroll`.
   - The `touchstart` path walks ancestors, so a scrolled pane under the finger is still reported even without those classes. The fallback scan used on `scroll` events still depends on those class names.
   - If you introduce a new scroll container class, update `injectNativeScrollHook()` in the same change.

3. Do not decide pull-to-refresh from `WebView.scrollY` alone.
   - Inner CSS overflow does not move the WebView document.
   - Hidden mounted panes, such as a Library tab that stays in the DOM, must not keep `contentCanScrollUp` true after the user leaves that pane. The hook already ignores elements that are not shown.

4. Verify in the Android app, not only in a mobile browser.
   - Install a build that includes the Android change if the native hook or swipe-refresh code moved.
   - Open Library on a phone-sized viewport.
   - Scroll down, then scroll back up, on Summary, Albums, Search, People, and any other tab you touched.
   - Repeat in Simple Mode and Advanced Mode.
   - At the top of a tab, confirm pull-to-refresh still works.
   - Also check a modal or viewer that scrolls internally, if that surface changed.

5. Ship Cloud and Android together when the contract changes.
   - A web-only viewport lock can break an older installed app that still keys off `WebView.scrollY`.
   - An Android-only hook change is useless until that APK is installed.
   - Record both sides in the release notes when either side of this contract moves.

## Files that own this contract

| Area | File |
| --- | --- |
| Pull-to-refresh intercept | `app/src/mobile/java/com/eyediatech/eyedeeaphotos/ui/WebViewSwipeRefreshLayout.kt` |
| Hook injection and restore | `app/src/mobile/java/com/eyediatech/eyedeeaphotos/MainActivity.kt` |
| JS bridge method | `app/src/main/java/com/eyediatech/eyedeeaphotos/bridge/EyedeeaPhotosJsBridge.kt` |
| WebView wrapper layout | `app/src/mobile/res/layout/activity_main.xml` |
| Cloud mobile Library scroll panes | Cloud `web/src/components/pages/LibraryPage.jsx`, `web/src/components/tabs/BrowseMobileLayout.jsx`, `web/src/index.css`, `web/src/App.jsx` |

Fire TV does not wrap its `WebView` in `SwipeRefreshLayout`. This precaution is for the phone/tablet app.
