# pipeline

Product catalog, product checks, post texts, images and ready posts (Sprints 5 to 8).

## Sprint 5: products come in and are checked

- `Helper.kt`: `ProcessHelper` runs the Python helper as a child process (JSON lines), with a time limit per job,
  restart after a timeout or a crash, and a clean environment (no secrets, no proxies).
- `SourceLoader.kt`, `ProductChecker.kt`: read one listed website or feed through the helper and tell each product what
  happened. A failed load never says "not found"; a page that reads as empty counts as a failed load.
- `CheckRunner.kt`: every enabled source once every 2 hours, each at its own spot in the window; at most 4 sites at once and
  one request every 2 seconds per site (`SiteGate`); after a sleep it waits for the next spot instead of catching up;
  `FailedCheckMonitor` is the hook for the 24-hour failed-check alert (the approval bot plugs into it in Sprint 9).
- `ChannelPostParser.kt`, `ChannelIntake.kt`: products from the owner's own channel.

### The product post format (owner to confirm)

The first line is `#product`, then one `Key: value` per line. Posts without the marker are ignored.

```
#product
Title: Game Coins 500
Type: coins            (coins, gift card or subscription; optional, the channel's own type is the default)
Price: 4.99 USD
Stock: in stock        (in stock, sold out, or a number; optional)
Link: https://shop.example/coins-500
Description: 500 coins, delivered at once.
```

An edit to a post is a new check with the new words; deleting a post archives its product; the same product posted
twice is added once.
