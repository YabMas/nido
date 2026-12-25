// <dock-frame>: dockview's layout around the panel contents a server renders and patches by id.
//
// The arrangement is the browser's: dockview's grid plus which panels sit in a host's embed slot,
// kept in localStorage under 'nido.libraries.dock:<page>', restored on load, and followed when
// another tab writes it. The server never sees it.
//
// A panel's content element is moved, never copied: into a dockview panel's wrapper, or into the
// slot that embeds it. Every panel is rendered 'always', so an inactive tab stays in the document
// and a patch by id reaches it. A panel is present while its element's data-dock-present is not
// "false"; that attribute is the server's, so the frame watches it and hides an absent panel's
// place — its group when the group holds nothing present, else its tab — without changing the
// arrangement, so it comes back where it was.
(() => {
  if (customElements.get('dock-frame')) return;
  const dv = window.dockview;
  const KEY = (page) => 'nido.libraries.dock:' + page;
  const present = (el) => el.dataset.dockPresent !== 'false';

  // dockview's bundle injects its stylesheet into the head, unlayered, and an unlayered rule beats
  // every rule a host writes in a cascade layer. It moves into the frame's layer (data-dock-layer),
  // the one the host orders beneath its own, once per document.
  const relayer = (layer) => {
    for (const s of document.head.querySelectorAll('style:not([data-dock-layered])')) {
      if (s.textContent.includes('.dv-groupview') && !s.textContent.startsWith('@layer')) {
        s.textContent = '@layer ' + layer + ' {\n' + s.textContent + '\n}';
        s.dataset.dockLayered = layer;
      }
    }
  };

  class DockFrame extends HTMLElement {
    connectedCallback() {
      if (this.api) return;
      this.page = this.dataset.dockPage;
      if (this.dataset.dockLayer) relayer(this.dataset.dockLayer);
      this.panels = new Map();   // kind → its content element
      this.tabs = new Map();     // kind → its tab element
      for (const el of this.querySelectorAll(':scope > [data-dock-panel]')) {
        this.panels.set(el.dataset.dockPanel, el);
      }
      this.slots = new Map();    // host kind → its slot element
      for (const s of this.querySelectorAll('[data-dock-slot]')) {
        this.slots.set(s.dataset.dockSlot, s);
        this.wireSlot(s);
      }
      this.embeds = {};          // host kind → kinds embedded in its slot
      this.dragging = null;      // the kind dragged out of a slot, while it is

      const host = document.createElement('div');
      host.className = 'dock-host';
      this.append(host);
      this.api = dv.createDockview(host, {
        theme: dv.themeLight,
        defaultRenderer: 'always',
        disableFloatingGroups: true,
        createComponent: ({ name }) => {
          const wrap = document.createElement('div');
          wrap.className = 'dock-content';
          const el = this.panels.get(name);
          if (el) wrap.append(el);
          return { element: wrap, init() {} };
        },
        defaultTabComponent: 'dock-tab',
        createTabComponent: ({ id }) => this.tab(id),
        createRightHeaderActionComponent: (group) => this.maximiser(group),
        createGroupDragGhostComponent: (group) => this.ghost(group),
      });

      this.restore(this.stored() || this.defaults());
      // A move can leave a group holding only absent panels, so presence is re-read after every
      // change; it touches only what disagrees, so the changes it makes in turn settle at once.
      this.api.onDidLayoutChange(() => { this.save(); this.presence(); });
      this.api.onUnhandledDragOver((e) => { if (this.dragging) e.accept(); });
      this.api.onDidDrop((e) => this.undock(e));
      // An empty slot is a drop target only while a tab is being dragged.
      this.api.onWillDragPanel(() => this.classList.add('dock-dragging'));
      addEventListener('dragend', () => this.classList.remove('dock-dragging'), true);
      addEventListener('drop', () => this.classList.remove('dock-dragging'), true);

      this.watch = new MutationObserver(() => this.presence());
      for (const el of this.panels.values()) {
        this.watch.observe(el, { attributes: true, attributeFilter: ['data-dock-present'] });
      }
      this.presence();
      addEventListener('storage', (e) => {
        if (e.key === KEY(this.page) && e.newValue) {
          try { this.restore(JSON.parse(e.newValue)); this.presence(); } catch (_) {}
        }
      });
    }

    // ── the arrangement ───────────────────────────────────────────────────────────

    stored() {
      try { return JSON.parse(localStorage.getItem(KEY(this.page))); } catch (_) { return null; }
    }

    defaults() {
      let d = {};
      try { d = JSON.parse(this.dataset.dockDefault || '{}'); } catch (_) {}
      return { groups: d.groups || [], embeds: d.embeds || {} };
    }

    // Stored without the groups presence hid: dockview serialises a hidden group as such, and
    // reports the hiding as a layout change after the fact, so it is dropped here rather than raced.
    save() {
      if (this.restoring) return;
      const shown = (node) => {
        if (!node || typeof node !== 'object') return node;
        const { visible, ...rest } = node;
        if (Array.isArray(rest.data)) rest.data = rest.data.map(shown);
        return rest;
      };
      try {
        const grid = this.api.toJSON();
        grid.grid = { ...grid.grid, root: shown(grid.grid.root) };
        localStorage.setItem(KEY(this.page), JSON.stringify({ grid, embeds: this.embeds }));
      } catch (_) {}
    }

    // An arrangement — stored ({grid, embeds}) or default ({groups, embeds}) — applied to the
    // panels this page has. A kind it does not place is added as a tab of the first group; a
    // place for a kind the page lacks is dropped.
    restore(state) {
      this.restoring = true;
      try {
        // Every element out of its slot first, so a grid that now holds it can take it.
        for (const [kind, el] of this.panels) if (el.closest('[data-dock-slot]')) this.park(el);
        this.embeds = {};
        let grid = false;
        if (state.grid) {
          try { this.api.fromJSON(state.grid); grid = true; } catch (_) { this.api.clear(); }
        }
        // A stored grid that no longer restores gives way to the page's default, embeds included.
        if (!grid) {
          if (state.grid) state = this.defaults();
          this.api.clear();
          this.build(state.groups || []);
        }
        for (const p of [...this.api.panels]) if (!this.panels.has(p.id)) p.api.close();
        for (const [host, kinds] of Object.entries(state.embeds || {})) {
          for (const kind of kinds) this.embed(host, kind);
        }
        for (const kind of this.panels.keys()) {
          if (!this.api.getPanel(kind) && !this.embedded(kind)) this.add(kind);
        }
      } finally {
        this.restoring = false;
      }
      this.save();
    }

    build(groups) {
      let prev = null;
      for (const kinds of groups) {
        let first = null;
        for (const kind of kinds) {
          if (!this.panels.has(kind)) continue;
          const position = first ? { referencePanel: first, direction: 'within' }
                         : prev ? { referenceGroup: prev, direction: 'right' } : undefined;
          const p = this.add(kind, position);
          if (!first) first = p;
        }
        if (first) prev = first.group;
      }
    }

    add(kind, position) {
      const el = this.panels.get(kind);
      const first = this.api.groups[0];
      return this.api.addPanel({
        id: kind, component: kind, title: el.dataset.dockTitle || kind,
        position: position || (first ? { referenceGroup: first, direction: 'within' } : undefined),
      });
    }

    // An element no panel holds yet, kept in the frame until one does.
    park(el) { this.append(el); }

    embedded(kind) { return Object.values(this.embeds).some((ks) => ks.includes(kind)); }

    accepts(host, kind) {
      const s = this.slots.get(host);
      return !!s && kind !== host && (s.dataset.dockAccepts || '').split(' ').includes(kind);
    }

    // Kind `kind` embedded in host `host`'s slot, its dockview panel closed. The element is moved
    // into the slot before the panel closes, so closing disposes only the wrapper.
    embed(host, kind) {
      if (!this.accepts(host, kind) || this.embedded(kind)) return false;
      const el = this.panels.get(kind);
      if (!el) return false;
      this.slots.get(host).append(el);
      const p = this.api.getPanel(kind);
      if (p) p.api.close();
      (this.embeds[host] = this.embeds[host] || []).push(kind);
      return true;
    }

    // ── the slot ──────────────────────────────────────────────────────────────────

    wireSlot(s) {
      const handle = document.createElement('div');
      handle.className = 'dock-handle';
      handle.draggable = true;
      handle.title = 'Drag out to dock it in the layout';
      handle.textContent = '⠿';
      s.prepend(handle);
      handle.addEventListener('dragstart', (e) => {
        const kind = (this.embeds[s.dataset.dockSlot] || [])[0];
        if (!kind) { e.preventDefault(); return; }
        this.dragging = { host: s.dataset.dockSlot, kind };
        e.dataTransfer.setData('text/plain', kind);
        e.dataTransfer.effectAllowed = 'move';
      });
      handle.addEventListener('dragend', () => { this.dragging = null; });

      // A dockview tab dropped on the slot: dockview's own drop targets never see it.
      const kindOver = () => {
        const d = dv.getPanelData();
        return d && d.panelId && this.accepts(s.dataset.dockSlot, d.panelId) ? d.panelId : null;
      };
      for (const type of ['dragenter', 'dragover']) {
        s.addEventListener(type, (e) => {
          if (!kindOver()) return;
          e.preventDefault();
          e.stopPropagation();
          s.classList.add('dock-drop');
        });
      }
      s.addEventListener('dragleave', (e) => {
        if (!s.contains(e.relatedTarget)) s.classList.remove('dock-drop');
      });
      s.addEventListener('drop', (e) => {
        s.classList.remove('dock-drop');
        const kind = kindOver();
        if (!kind) return;
        e.preventDefault();
        e.stopPropagation();
        if (this.embed(s.dataset.dockSlot, kind)) { this.presence(); this.save(); }
      });
    }

    // A slot's panel dropped on the layout: docked there as a panel of its own.
    undock(e) {
      const d = this.dragging;
      if (!d) return;
      this.dragging = null;
      const el = this.panels.get(d.kind);
      this.embeds[d.host] = (this.embeds[d.host] || []).filter((k) => k !== d.kind);
      this.park(el);
      const direction = dv.positionToDirection(e.position);
      this.add(d.kind, e.group ? { referenceGroup: e.group, direction } : { direction });
      this.presence();
      this.save();
    }

    // ── tabs, maximise, presence ─────────────────────────────────────────────────

    tab(kind) {
      const el = document.createElement('div');
      el.className = 'dock-tab';
      el.addEventListener('dblclick', () => this.toggleMaximised(this.api.getPanel(kind)));
      this.tabs.set(kind, el);
      return {
        element: el,
        init: (params) => { el.textContent = params.title || kind; },
      };
    }

    // What follows the pointer while a whole group is dragged. dockview's own states a font size of
    // its own; this one takes the tabs' size and colours, read off the group because the browser
    // draws it from the body, outside the theme.
    ghost(group) {
      const el = document.createElement('div');
      el.className = 'dock-ghost';
      return {
        element: el,
        init: () => {
          const theme = getComputedStyle(group.element);
          const read = (name) => theme.getPropertyValue(name);
          el.style.fontSize = read('--dv-tabs-and-actions-container-font-size');
          el.style.color = read('--dv-activegroup-visiblepanel-tab-color');
          el.style.backgroundColor = read('--dv-activegroup-visiblepanel-tab-background-color');
          el.textContent = `Multiple Panels (${group.size})`;
        },
      };
    }

    toggleMaximised(panel) {
      if (!panel) return;
      if (this.api.hasMaximizedGroup()) this.api.exitMaximizedGroup();
      else panel.api.maximize();
    }

    maximiser(group) {
      const el = document.createElement('button');
      el.type = 'button';
      el.className = 'dock-maximise';
      const draw = () => {
        const on = this.api.hasMaximizedGroup();
        el.textContent = on ? '⤡' : '⤢';
        el.title = on ? 'Restore' : 'Maximise';
      };
      el.addEventListener('click', () => this.toggleMaximised(group.activePanel));
      const sub = this.api.onDidMaximizedGroupChange(draw);
      return { element: el, init: draw, dispose: () => sub.dispose() };
    }

    // Every absent panel's place hidden and every present one's shown: a group none of whose
    // panels is present, a tab whose panel is not (another tab of its group made active), and a
    // slot none of whose embedded panels is.
    // Hiding and showing a place is not a change to the arrangement (see save).
    presence() {
      for (const group of this.api.groups) {
        const live = group.panels.filter((p) => this.panels.has(p.id) && present(this.panels.get(p.id)));
        if (group.api.isVisible !== (live.length > 0)) group.api.setVisible(live.length > 0);
        for (const p of group.panels) {
          const on = live.includes(p);
          const t = this.tabs.get(p.id);
          if (t && t.parentElement) t.parentElement.classList.toggle('dock-absent', !on);
        }
        if (live.length && !live.includes(group.activePanel)) live[0].api.setActive();
      }
      for (const [host, s] of this.slots) {
        const kinds = this.embeds[host] || [];
        const any = kinds.some((k) => this.panels.has(k) && present(this.panels.get(k)));
        s.classList.toggle('dock-absent', !any && kinds.length > 0);
        s.classList.toggle('dock-empty', kinds.length === 0);
      }
    }
  }

  customElements.define('dock-frame', DockFrame);
})();
