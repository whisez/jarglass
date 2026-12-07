// JarGlass 3D identity: a small, purely decorative rotating glass/metal object on the "Çıkar" (home) screen,
// built with Three.js (vendored locally in vendor/three.module.min.js — no CDN fetch, CSP stays script-src 'self').
// Self-contained and best-effort: any failure (no WebGL, import error, ...) falls back to the static 2D cube
// icon that is already in the markup, and never touches anything else in the app.
(async () => {
  const canvas = document.getElementById('identityCanvas');
  const fallback = document.getElementById('identityFallback');
  if (!canvas) return; // not on this screen/build

  const showFallback = () => {
    canvas.style.display = 'none';
    if (fallback) fallback.style.display = 'grid';
  };

  // Cheap feature check before paying for the (sizeable) Three.js import at all. Done on a throwaway canvas,
  // never on the real one: a canvas keeps whatever attributes its FIRST getContext() call used, so the real
  // canvas's first call must be Three.js's own (antialias/alpha included), not this probe's.
  let supported = false;
  try {
    const probe = document.createElement('canvas');
    supported = !!(probe.getContext('webgl2') || probe.getContext('webgl'));
  } catch (ignored) { /* some environments throw instead of returning null */ }
  if (!supported) { showFallback(); return; }

  let THREE;
  try {
    THREE = await import('./vendor/three.module.min.js');
  } catch (err) {
    console.warn('[identity3d] Three.js yüklenemedi, statik ikona dönülüyor:', err);
    showFallback();
    return;
  }

  try {
    const parent = canvas.parentElement;
    const size = () => Math.max(1, Math.min(parent.clientWidth, parent.clientHeight) || 140);

    const renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true });
    renderer.setPixelRatio(Math.min(2, window.devicePixelRatio || 1));
    renderer.setSize(size(), size(), false);

    const scene = new THREE.Scene();
    const camera = new THREE.PerspectiveCamera(38, 1, 0.1, 100);
    camera.position.set(0, 0.4, 4.6);

    // Theme accent colour (the same hue the rest of the app's glow/accent uses), read live so the object
    // always matches whatever accent the user picked — never a hard-coded brand colour of its own.
    // A custom property's raw value (e.g. "hsl(var(--ah) ...)") isn't something Color can parse directly,
    // so it's resolved the way the browser itself would: apply it to a throwaway element and read back
    // the computed, already-resolved "rgb(...)" string.
    const resolveCssColor = (varName, fallback) => {
      const probe = document.createElement('div');
      probe.style.cssText = `position:absolute;visibility:hidden;color:var(${varName})`;
      document.body.appendChild(probe);
      const resolved = getComputedStyle(probe).color;
      probe.remove();
      return resolved && resolved !== 'rgba(0, 0, 0, 0)' ? resolved : fallback;
    };
    const accent = new THREE.Color(resolveCssColor('--accent-strong', '#9ad8ae'));
    const silver = new THREE.Color('#c9d2de');

    scene.add(new THREE.AmbientLight(0xffffff, 0.55));
    const key = new THREE.DirectionalLight(0xffffff, 1.1);
    key.position.set(2, 3, 2);
    scene.add(key);
    const rim = new THREE.DirectionalLight(accent, 0.8);
    rim.position.set(-2, -1, -2);
    scene.add(rim);

    const group = new THREE.Group();
    scene.add(group);

    // Outer shell: a translucent "glass" cube holding the structure — the JarGlass identity the spec asks
    // for ("a metallic glass cube containing a Java class structure"), kept to plain Three.js primitives
    // (no environment map / transmission pass) so it renders the same with no extra setup.
    const shell = new THREE.Mesh(
      new THREE.BoxGeometry(2.1, 2.1, 2.1),
      new THREE.MeshPhysicalMaterial({ color: silver, transparent: true, opacity: 0.16, roughness: 0.25, metalness: 0.2, side: THREE.DoubleSide }),
    );
    group.add(shell);
    group.add(new THREE.LineSegments(new THREE.EdgesGeometry(shell.geometry), new THREE.LineBasicMaterial({ color: silver, transparent: true, opacity: 0.5 })));

    // Inner "class structure": a small lattice of nodes (fields/methods) and the edges connecting them
    // (references) — an actual tiny graph, not a random decorative shape.
    const nodePositions = [
      [0, 0.8, 0], [-0.7, -0.3, 0.5], [0.7, -0.3, 0.5], [0, -0.3, -0.75], [0, -0.9, 0],
    ];
    const edges = [[0, 1], [0, 2], [0, 3], [1, 4], [2, 4], [3, 4], [1, 2], [2, 3]];
    const nodeGeo = new THREE.SphereGeometry(0.1, 16, 16);
    const nodeMat = new THREE.MeshBasicMaterial({ color: accent });
    for (const p of nodePositions) {
      const node = new THREE.Mesh(nodeGeo, nodeMat);
      node.position.set(...p);
      group.add(node);
    }
    const linePositions = new Float32Array(edges.length * 6);
    edges.forEach(([a, b], i) => {
      linePositions.set([...nodePositions[a], ...nodePositions[b]], i * 6);
    });
    const lineGeo = new THREE.BufferGeometry();
    lineGeo.setAttribute('position', new THREE.BufferAttribute(linePositions, 3));
    group.add(new THREE.LineSegments(lineGeo, new THREE.LineBasicMaterial({ color: accent, transparent: true, opacity: 0.75 })));

    let speed = 1; // mirrors the app's own "animation speed" setting; 0 = fully static (reduced motion)
    const syncSpeed = () => {
      const raw = Number(document.documentElement.dataset.anim === 'off' ? 0 : (getComputedStyle(document.documentElement).getPropertyValue('--anim') || '1'));
      speed = Number.isFinite(raw) ? raw : 1;
    };
    syncSpeed();
    new MutationObserver(syncSpeed).observe(document.documentElement, { attributes: true, attributeFilter: ['data-anim', 'style'] });

    let raf = 0;
    let visible = true;
    new IntersectionObserver((entries) => { visible = entries[0]?.isIntersecting ?? true; }, { threshold: 0.01 }).observe(canvas);

    const resize = () => {
      const s = size();
      renderer.setSize(s, s, false);
      camera.aspect = 1;
      camera.updateProjectionMatrix();
    };
    new ResizeObserver(resize).observe(parent);
    resize();

    const tick = () => {
      raf = requestAnimationFrame(tick);
      if (!visible) return;
      group.rotation.y += 0.004 * (speed || 0.001);
      group.rotation.x = Math.sin(Date.now() / 4000) * 0.15;
      renderer.render(scene, camera);
    };
    tick();

    window.addEventListener('beforeunload', () => cancelAnimationFrame(raf));
  } catch (err) {
    console.warn('[identity3d] 3D sahne kurulamadı, statik ikona dönülüyor:', err);
    showFallback();
  }
})();
