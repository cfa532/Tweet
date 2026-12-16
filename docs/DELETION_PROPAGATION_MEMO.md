# Memo: how deletion spreads between servers

Date: 2026-12-16. Status: **decided, not implemented.**

## Decision

Deleting a post, comment or account removes it from its home server only. Other
servers that hold a copy keep it. This is intentional. Do not add code that
removes or empties those copies.

This memo records how Leither behaves and what a spreading deletion would take, so
that it does not have to be worked out again.

## What happens today

The home server withdraws the object from publication (`MiMeiUnpublish`), deletes
its versions (`MMDelVers`) and drops the parent's reference (`MMDelRef`).

- On the home server, the object is gone.
- On other servers, an existing copy stays and can still be opened by its ID. The
  copies did not change in the three minutes or more that we watched.
- Leither sends new versions to the servers that hold a copy. We found no
  documented function that sends a removal, and saw none happen.

## What we measured

Tested on the debug app with throwaway accounts, across five servers running
Leither V0.24.71 to V0.24.87.

1. **Only registered holders are updated.** A server that pulls a copy with
   `MiMeiSync` and does not register with `MiMeiProvide` keeps the old version.
2. **A post copied along with its account is not registered by itself.** It is
   refreshed only through the account.
3. **A new account version does not refresh all its posts.** Leither fetches a
   post again only when the account's references to it, added up over the versions
   each side has, have increased. In practice that is the newest post or two. This
   rule is inferred from logs: it fits every run we made, but Leither does not
   document it.
4. **Timing is not a factor.** Gaps of 0 to 40 seconds between publishing a post
   and its account gave the same result.
5. **Shanghai cannot register from the app.** Leither answers `no publish rights`.
   The same request works from the command line on that server. Copies the app makes
   there therefore never update. The cause is not known.

Point 3 also affects edits: editing an older post may not reach servers that hold
it only through the account.

## How a spreading deletion could work

Not implemented. The approach that fits the measurements:

1. Publish an **empty version** of the post instead of deleting its versions. The
   apps already treat an object without content as not found.
2. Delete the older versions, which still hold the content.
3. Keep the account's reference to the post and **add two more**, so that every
   holder of the account fetches the empty post.
4. For an account, do this for each post, then empty the account last, so a failed
   deletion can be repeated by its owner.

Comments work the same way, with the post as the parent.

How far this was tested:

- Deleting one post with steps 1 and 2 cleared it from the servers that had it. The
  post was recent, so it was refreshed without step 3.
- Emptying an account reached all five servers.
- Posts of a deleted account stayed readable on most servers without step 3.
- Step 3 was tested by hand once: the log shows the other server fetching the post.
  The full sequence passed unit tests but was **not** confirmed on live servers.

Costs and limits:

- About 3 seconds of saving per post on gen8, plus about 3 seconds of publishing.
- The empty objects and the extra references stay for good.
- Unregistered copies, including those the app makes on Shanghai, would not change.
- Copies left by earlier deletions would not change.
- It depends on undocumented Leither behaviour that a later version may change.

A removal function in Leither itself would be cleaner than any of this.
