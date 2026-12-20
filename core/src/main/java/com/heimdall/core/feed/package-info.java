/**
 * The signed announcement feed (departure D94): plain-text notices for in-game admins and four
 * switches that hold back or hurry an automatic update, fetched unauthenticated from
 * {@code https://api.bifrost.gg/plugin/feed}.
 *
 * <p>Nothing here runs, downloads or configures anything. A feed whose signature does not verify
 * against a key compiled into {@link com.heimdall.core.feed.FeedKeys} is ignored entirely, and
 * every field the plugin does not know is ignored too.
 */
package com.heimdall.core.feed;
