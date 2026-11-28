# ChichiNini – Two Player Reaction Game

A mobile-first two-player reflex game using 50 illustrated cards.

## Play rules
- A match contains 25 randomly selected cards from the 50-card set, without duplicates.
- A 3-second countdown starts each round.
- Both players see the same card, mirrored for the opposite side of the phone.
- The first player to physically grab their cup and press their claim button wins the round.
- Both buttons lock after a claim; the next round follows.
- Scores are hidden until all 25 rounds finish.

## Files
- `index.html` – screen structure
- `style.css` – responsive/mobile styles
- `script.js` – round logic and scoring
- `images/horizontal/` – cards 01–25 (the sample files in this folder are portrait-oriented)
- `images/vertical/` – cards 26–50 (the sample files in this folder are landscape-oriented)

**Note on image orientation:** The folder labels do not match the actual visual orientation of the uploaded samples. The game detects each image's intrinsic width/height when loaded and applies a portrait or landscape fit automatically, rather than trusting the folder name.

## Run locally
Open `index.html` in a modern browser. All assets are local relative paths. For the most reliable testing, serve the `ChichiNini` folder through a local static server (for example VS Code Live Server).

## Match settings
The game is set to 25 rounds, matching the original rules.
