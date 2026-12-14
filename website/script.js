const menu = document.querySelector("#links");
const toggle = document.querySelector("#toggle");
function setMenu(open) {
  menu.classList.toggle("open", open);
  toggle.setAttribute("aria-expanded", String(open));
}
toggle.onclick = () => {
  const open = !menu.classList.contains("open");
  setMenu(open);
  if (open) menu.querySelector("a").focus();
};
document.querySelector("header").addEventListener("focusout", (event) => {
  if (!event.currentTarget.contains(event.relatedTarget)) setMenu(false);
});
document.addEventListener("click", (e) => {
  if (!toggle.contains(e.target)) setMenu(false);
});
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape" && menu.classList.contains("open")) {
    setMenu(false);
    toggle.focus();
  }
});
const tour = document.querySelector(".tour");
if (tour) {
  const tracks = [...tour.querySelectorAll(".playlist a")];
  const fan = tour.querySelector(".fan");
  const featured = fan.querySelector(".featured");
  const viewer = document.querySelector("dialog");
  const preview = viewer.querySelector("img");
  let current = 0;
  const wrap = (n) => (n + tracks.length) % tracks.length;

  function show(index) {
    current = wrap(index);
    const active = tracks[current];
    const name = active.querySelector("span").textContent;
    for (const track of tracks) {
      if (track === active) track.setAttribute("aria-current", "true");
      else track.removeAttribute("aria-current");
    }
    featured.href = active.href;
    featured.querySelector("img").src = active.href;
    featured.querySelector("img").alt = name;
    fan.querySelector("#prev img").src = tracks[wrap(current - 1)].href;
    fan.querySelector("#next img").src = tracks[wrap(current + 1)].href;
    tour.querySelector("output").textContent =
      "0" + (current + 1) + " / 0" + tracks.length;
    tour.querySelector("output").setAttribute("aria-label", name);
  }
  tracks.forEach((track, i) => {
    track.onclick = (event) => {
      if (event.ctrlKey || event.metaKey || event.shiftKey) return;
      event.preventDefault();
      show(i);
    };
  });
  tour.querySelector("#prev").onclick = () => show(current - 1);
  tour.querySelector("#next").onclick = () => show(current + 1);
  for (const btn of tour.querySelectorAll("[data-step]"))
    btn.onclick = () => show(current + Number(btn.dataset.step));
  tour.onkeydown = (e) => {
    if (e.key === "ArrowRight" || e.key === "ArrowLeft") {
      e.preventDefault();
      show(current + (e.key === "ArrowRight" ? 1 : -1));
      if (tracks.includes(e.target)) tracks[current].focus();
    }
  };
  let start;
  fan.ontouchstart = (e) => {
    start = e.touches.length === 1 ? e.touches[0] : null;
  };
  fan.addEventListener(
    "touchend",
    (e) => {
      if (!start) return;
      const dx = e.changedTouches[0].clientX - start.clientX;
      const dy = e.changedTouches[0].clientY - start.clientY;
      if (Math.abs(dx) > 40 && Math.abs(dx) > Math.abs(dy)) {
        e.preventDefault();
        show(current + (dx < 0 ? 1 : -1));
      }
      start = null;
    },
    { passive: false },
  );
  featured.onclick = (e) => {
    if (e.ctrlKey || e.metaKey || e.shiftKey) return;
    e.preventDefault();
    preview.src = featured.href;
    preview.alt = featured.querySelector("img").alt;
    viewer.showModal();
  };
  viewer.onclick = (e) => {
    if (e.target !== preview) viewer.close();
  };
}
function highlightLink() {
  const current = location.pathname.endsWith("docs.html")
    ? "docs.html"
    : "index.html" + location.hash;
  const links = Array.from(menu.querySelectorAll("a"));
  const selected =
    links.find((link) => link.getAttribute("href") === current) || links[0];
  for (const link of links) {
    if (link === selected)
      link.setAttribute(
        "aria-current",
        current.includes("#") ? "location" : "page",
      );
    else link.removeAttribute("aria-current");
  }
}
window.addEventListener("hashchange", highlightLink);
highlightLink();
