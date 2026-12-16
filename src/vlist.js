// Liste virtualisée paginée : seuls les éléments visibles existent dans le DOM,
// les données sont demandées au backend Rust par pages. Fluide même avec 100 000 entrées.
export class VList {
  /**
   * @param {object} o
   * @param {HTMLElement} o.el        conteneur scrollable
   * @param {'rows'|'grid'} o.mode
   * @param {number} o.rowH           hauteur d'une ligne (rows) — ignorée en grid
   * @param {(w:number)=>{cols:number,rowH:number}} [o.gridFn]  calcule colonnes/hauteur selon la largeur
   * @param {(offset:number,limit:number)=>Promise<{total:number,items:any[]}>} o.fetch
   * @param {(item:any,index:number)=>HTMLElement} o.render
   * @param {()=>HTMLElement} o.skeleton
   * @param {(total:number)=>void} [o.onTotal]
   */
  constructor(o) {
    Object.assign(this, o);
    this.pageSize = 60;
    this.pages = new Map();
    this.nodes = new Map();
    this.total = 0;
    this.gen = 0;
    this.cols = 1;
    this.rowSize = o.rowH || 64;
    this.inner = document.createElement("div");
    this.inner.className = "vl-inner";
    this.el.classList.add("vl");
    this.el._vl = this;
    this.el.append(this.inner);
    this._raf = 0;
    this.el.addEventListener("scroll", () => this.schedule(), { passive: true });
    this.ro = new ResizeObserver(() => this.relayout());
    this.ro.observe(this.el);
  }

  destroy() {
    this.ro.disconnect();
    this.gen++;
  }

  schedule() {
    if (this._raf) return;
    this._raf = requestAnimationFrame(() => {
      this._raf = 0;
      this.update();
    });
  }

  async reset(keep = false) {
    const keepTop = keep ? this.el.scrollTop : 0;
    const gen = ++this.gen;
    this.pages.clear();
    this.nodes.forEach((n) => n.remove());
    this.nodes.clear();
    this.el.scrollTop = 0;
    this.total = 0;
    this.inner.style.height = "0px";
    try {
      const first = await this.fetch(0, this.pageSize);
      if (gen !== this.gen) return;
      this.pages.set(0, first.items);
      this.total = first.total;
      this.onTotal && this.onTotal(first.total);
      this.relayout();
      if (keep) { this.el.scrollTop = keepTop; this.update(); }
    } catch (e) {
      if (gen !== this.gen) return;
      this.onError && this.onError(e);
    }
  }

  relayout() {
    const w = this.el.clientWidth;
    if (!w) return;
    if (this.mode === "grid") {
      const g = this.gridFn(w);
      this.cols = g.cols;
      this.rowSize = g.rowH;
    } else {
      this.cols = 1;
      this.rowSize = this.rowH;
    }
    this.colW = w / this.cols;
    const rows = Math.ceil(this.total / this.cols);
    this.inner.style.height = rows * this.rowSize + "px";
    this.nodes.forEach((n) => n.remove());
    this.nodes.clear();
    this.update();
  }

  /** Navigation télécommande : déplace le focus d'un élément à l'autre, même hors du DOM virtualisé.
   *  Renvoie true si la touche est gérée ; false quand on sort de la liste (bord haut / gauche). */
  step(active, dir, n = 1) {
    let cur = -1;
    for (const [i, n] of this.nodes) if (n === active) { cur = i; break; }
    if (cur < 0) return false;
    const col = cur % this.cols;
    let j = cur;
    const row = Math.floor(cur / this.cols);
    if (dir === "down") j = cur + this.cols * n;
    else if (dir === "up") {
      // sauts en arrière : on s'arrête sur la première ligne ; on ne sort de la liste que depuis la première ligne
      if (row === 0) return false;
      j = Math.max(col, cur - this.cols * n);
    }
    else if (dir === "right") j = col < this.cols - 1 ? cur + 1 : -2;
    else if (dir === "left") j = col > 0 ? cur - 1 : -1;
    if (j === -2) return true; // bord droit : on reste
    if (j < 0) return false; // sort de la liste (barre d'outils, menu latéral)
    if (j >= this.total) {
      // fin de liste (ou dernière ligne partielle) : aller au tout dernier élément
      if (dir === "down" && cur < this.total - 1) j = this.total - 1;
      else return true;
    }
    this.focusIndex(j);
    return true;
  }

  /** Nombre de lignes visibles à la fois (pour les sauts de page). */
  pageRows() {
    return Math.max(1, Math.floor(this.el.clientHeight / this.rowSize) - 1);
  }

  focusIndex(j) {
    const rowTop = Math.floor(j / this.cols) * this.rowSize;
    const h = this.el.clientHeight;
    if (rowTop < this.el.scrollTop) this.el.scrollTop = rowTop;
    else if (rowTop + this.rowSize > this.el.scrollTop + h) this.el.scrollTop = rowTop + this.rowSize - h;
    this._wantFocus = j;
    this.update();
    const n = this.nodes.get(j);
    if (n && !n._skel) { n.focus({ preventScroll: true }); this._wantFocus = -1; }
  }

  itemAt(i) {
    const p = this.pages.get(Math.floor(i / this.pageSize));
    return p ? p[i % this.pageSize] : undefined;
  }

  update() {
    if (!this.total) return;
    const top = this.el.scrollTop;
    const h = this.el.clientHeight;
    const firstRow = Math.max(0, Math.floor(top / this.rowSize) - 3);
    const lastRow = Math.min(Math.ceil(this.total / this.cols) - 1, Math.ceil((top + h) / this.rowSize) + 3);
    const first = firstRow * this.cols;
    const last = Math.min(this.total - 1, (lastRow + 1) * this.cols - 1);

    for (const [i, n] of this.nodes) {
      if (i < first || i > last) {
        n.remove();
        this.nodes.delete(i);
      }
    }
    const needPages = new Set();
    for (let i = first; i <= last; i++) {
      const item = this.itemAt(i);
      let node = this.nodes.get(i);
      if (!node || (node._skel && item)) {
        const fresh = item ? this.render(item, i) : this.skeleton();
        fresh._skel = !item;
        fresh.style.position = "absolute";
        const row = Math.floor(i / this.cols);
        const col = i % this.cols;
        fresh.style.transform = `translate(${col * this.colW}px, ${row * this.rowSize}px)`;
        fresh.style.width = this.colW + "px";
        fresh.style.height = this.rowSize + "px";
        const hadFocus = node && node === document.activeElement;
        if (node) node.replaceWith(fresh);
        else this.inner.append(fresh);
        this.nodes.set(i, fresh);
        if (hadFocus || (this._wantFocus === i && item)) { fresh.focus({ preventScroll: true }); this._wantFocus = -1; }
        node = fresh;
      }
      if (!item) needPages.add(Math.floor(i / this.pageSize));
    }
    needPages.forEach((p) => this.load(p));
  }

  async load(p) {
    if (this.pages.has(p) || this._loading?.has(p)) return;
    this._loading = this._loading || new Set();
    this._loading.add(p);
    const gen = this.gen;
    try {
      const res = await this.fetch(p * this.pageSize, this.pageSize);
      if (gen !== this.gen) return;
      this.pages.set(p, res.items);
    } catch (e) {
      /* réessayé au prochain scroll */
    } finally {
      this._loading.delete(p);
    }
    if (gen === this.gen) this.update();
  }

  /** Re-rend un élément déjà chargé (ex. favori basculé). */
  refreshItem(i) {
    const n = this.nodes.get(i);
    const item = this.itemAt(i);
    if (n && item) {
      n._skel = true; // force le remplacement
      this.update();
    }
  }
}
