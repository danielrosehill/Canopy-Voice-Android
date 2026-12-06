Sessions, Tailscale, and a cleaner look.

- **Fresh conversations.** After a few minutes without talking (5 by default; Settings > Conversation) the old chat
  is cleared and Yossi starts a new conversation, so a quick request later doesn't continue an old one.
- **Works away from home.** Enter the server's Tailscale address; an optional fallback address (e.g. the home
  network one) is tried if the first can't be reached. **Test connection** checks the server and your token.
- **Knows who you are.** The header shows whose token the app is using.
- **Setup link.** `yossi://setup?...` fills in the server and token after you confirm.
- **New look.** System colours (Material You, light and dark), a mic button, a proper Settings screen in sections,
  clearer errors ("Away from home? Check that Tailscale is on.").
- **Android 17 (Pixel):** asks for the Local network permission so the home-network address works.
