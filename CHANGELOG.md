# Changelog

## 1.2.0 - Update 8 Ready

Hytale's Update 8 is out, and ItemForge runs on it. This time around there are also lots of fixes, mostly for batch edits and recipes. Nothing to reconfigure : drop in the new jar and your saved edits carry over.

---

### Update 8

- **Runs on Hytale 0.8.** Tested in game on 0.8.0 and 0.8.1. It no longer runs on older servers : if yours is still on 0.5, 0.6 or 0.7, stay on ItemForge 1.1.0.
- **New damage types are editable.** Hytale now has Crush, Earth, Lightning, Water and Wind. They show up in the Defense and Damage tabs with the rest.

### Fixed

- **Closing the dashboard with Escape no longer disconnects you.** A few seconds after you closed it with Escape, a leftover timer made the server update parts of the page you no longer had open, and the game kicked you. The dashboard now stops its timers when it closes.
- **Save & Close no longer saves This item edits to every copy.** With This item selected, Save only changed the stack in your hand, but Save & Close changed every copy of the item on the server. Both buttons save to the same place now.
- **Saving a stat no longer removes its other modifiers.** If a stat had more than one modifier, saving it kept only the first one.
- **A typo in items.json no longer wipes every edit.** If the file had a mistake in it, ItemForge started empty and the next save wrote over it. Now it loads your newest valid backup and keeps the broken file next to it, named items.json.corrupt- with the time, so you can fix it by hand.
- **The dashboard field filter froze the server.** Filtering by a field read every item in the game (7,771 on Update 8) while the server waited. It runs in the background now.
- **Durability edits reset the quality of held items.** Updating the stacks people hold to a new max durability lost the quality set on that one stack. It keeps it now, and also covers tools, ability slots and the rune bag.
- **Failed saves show up in chat.** If a save fails after the editor already said it was saved, you get a chat message instead of nothing.
- **Clearing a number box no longer saves the old value.** An empty box now means no change.

### Batch Edits

- **Edits on armor stats never applied.** Changing something like an armor's Health bonus in a batch failed on every item, 0 out of 4 in my test. It wrote the value in the wrong shape and the game refused it. It applies now, and Undo works on it.
- **Undo on a recipe batch no longer resets your older edits.** It used to put every recipe back to vanilla, including the ones you had changed by hand before the batch. It restores what you had now.
- **Batch scaling no longer skips recipes that use resources.** Recipes that take a resource like planks were left out. They're included now.
- **Resetting a recipe ItemForge created now removes it right away.** It used to stay craftable until a restart.

### Recipes

- **Recipe changes no longer go back to vanilla.** The game now rebuilds an item's recipes every time the item reloads, so saving any stat on an item quietly put its recipe back until the next restart. Your recipe changes stay now.
- **Saving a recipe no longer removes bench settings.** It used to throw away anything the editor doesn't show, like the augment tags Goblin paintings need at their bench.
- **/itemforge reload now applies recipe changes.** It used to read recipes.json again without applying anything. A value you deleted from items.json also stayed until a restart, and now it goes on reload.

### Smaller Fixes

- The dashboard grid no longer goes blank after a search.
- Fields with the same name in the batch picker say which group they're in, like Health (Armor Stats).
- The modified count updates right after a batch.
- The lore box no longer shows a raw msg key for items like the Goblin painting replicas.
- Batch results are now rounded, so items.json gets 13.6 instead of 13.600000000000001.
- Chat messages now use the item names players see in game.
- Two startup warnings on Update 8 are gone.

## 1.1.0 - Update 6 Ready

Hytale's Update 6 is out, and ItemForge works on it. Nothing to reconfigure, nothing to migrate :
drop in the new jar and carry on.

---

### Update 6

- **Runs on Hytale 0.6.** The same jar still runs on 0.5 servers, so you do not need a separate
  download if you have not updated yet.

### Fixed

- **Modded damage types are editable now.** If another mod added its own damage type, ItemForge
  never offered it in the Defense or Damage tabs : the list was frozen to the eight vanilla ones. It
  now reads the damage types your server actually has, so anything a mod registers shows up
  alongside the vanilla set. Environmental causes like Fall and Drowning stay hidden, since an item
  cannot meaningfully resist those.
- **A field type that never appeared now does.** Some item fields use an on/off value that ItemForge
  did not recognise, so they were silently missing from the editor entirely, on every version so
  far. They show up now.

## 1.0.1 - Runs On More Hosts

Small but important one. On some cheap, locked-down server hosts (PebbleHost and the like), ItemForge could fail to start with an error about a missing `libatomic.so.1` file, and there was nothing you could do about it from your side, since those hosts don't let you install system packages or touch the console. This release fixes it : ItemForge now carries that file itself, so it just works, with nothing for you to set up.

---

### The Fix
- **ItemForge starts on locked-down hosts now.** ItemForge's editor runs on a JavaScript engine (Vuetale) that needs a small system library called libatomic. Most servers already have it, but minimal hosts like PebbleHost don't ship it and won't let you add it, so the mod would crash on boot with `libatomic.so.1: cannot open shared object file`. ItemForge now bundles that file and loads it at startup, only on the hosts that actually need it. If your server was already running ItemForge fine, nothing changes for you.

Thanks to Guaz for reporting it.

## 1.0.0 - Initial Release

The initial public release of ItemForge. Edit any item's properties live, in game, no JSON and no restarts.

- Live editing for armor, weapons, tools, food, potions, gliders, and containers, applied instantly to every copy already in the world
- Works with items from any mod : reads each item's real schema through codec introspection instead of hardcoding known types
- Dashboard browser : grid or table view, search, filters (type, mod, quality, slot, status), sortable columns
- Editor tabs : Properties, Defense, Damage, Recipe, General
- Recipes : edit, create from scratch, or remove. Bench and panel selection, input materials with item search
- Custom name and lore, editable globally (the item type) or on the single stack a player is holding
- Batch operations across many items at once, with undo
- Modded-stat detection : picks up stats other mods register, weapons and armor, each labelled with the mod it came from
- Per-item and per-stack editing : the shared base item, or just the stack in someone's hand
- Inspect mode : crouch and right-click a held item to open it straight in the editor
- Editor extension API : other mods can add their own panel for data ItemForge can't read on its own (see docs/EXTENSIONS.md)
- Audit log of every change : who, what, when
- Permissions : per-section gates for stats, recipes, general properties, and reset
- Instant dashboard and editor open, even on servers running 50+ mods
- Mod credits page : `/credits` lists every installed mod and its authors, bundling Creditor (by Lordimass) as a library so creators always get credited
