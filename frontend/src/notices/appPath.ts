/** Longest link the contract allows (`Notification.link`, maxLength). */
const MAX_LINK = 500

/** A path of this app from its root: never `//host`, `/\host`, a scheme such as `javascript:`, or a blank. */
const APP_PATH = /^\/(?![/\\])[^\s\\]*$/

/**
 * The notice's link when it stays inside the app, for the router to open; undefined otherwise. The server already
 * drops any other link, this is the second check before navigating.
 */
export function appPath(link: string | null | undefined): string | undefined {
  return link && link.length <= MAX_LINK && APP_PATH.test(link) ? link : undefined
}
