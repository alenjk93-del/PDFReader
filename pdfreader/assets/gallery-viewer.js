/* PDF Читатель: свайп между PDF в папке + запрет уменьшения меньше экрана.
   Внедряется из MainActivity после загрузки viewer.html.
   - Масштаб не опускается ниже "страница целиком на экране" (page-fit):
     floor = min(fit-width, fit-height). НЕ max: у широких (альбомных)
     чертежей max брал fit-height, страница становилась шире экрана,
     открывалась увеличенной, а clamp дёргал масштаб туда-сюда.
   - Свайп влево/вправо одним пальцем (только на минимальном масштабе,
     только в режиме галереи) листает PDF, а не двигает страницу.
   - Перелистывание — как в галерее, БЕЗ перезагрузки страницы:
     старая страница уезжает в сторону свайпа (220 мс), следующий файл
     открывается в том же просмотрщике через PDFViewerApplication.open(),
     а новая страница въезжает с другой стороны (240 мс) только после
     того, как её первая страница реально отрисована (событие
     pagerendered). Поэтому нет тёмной паузы и прыжков: въезд никогда
     не случается раньше рендера и никогда — на пустой странице.
     Если открытие на месте почему-то не удалось — запасной путь
     Android.reopenCurrent() (старая полная перезагрузка). */
(function () {
  if (window.__gallerySwipeInstalled) return;
  window.__gallerySwipeInstalled = true;

  var transitioning = false;
  var awaitingEntry = false;
  var entryTimer = null;
  var entryDir = 0; // откуда въезжает новый файл: 1 — справа, -1 — слева

  function container() { return document.getElementById('viewerContainer'); }

  function installShareButton() {
    try {
      if (document.getElementById('secondaryShare')) return;
      var printBtn = document.getElementById('secondaryPrint');
      if (!printBtn || !printBtn.parentNode) return;
      if (!document.getElementById('secondaryShareStyle')) {
        var style = document.createElement('style');
        style.id = 'secondaryShareStyle';
        style.textContent = '#secondaryToolbar #secondaryShare::before{' +
          '-webkit-mask-image:url("data:image/svg+xml,%3Csvg xmlns=%27http://www.w3.org/2000/svg%27 viewBox=%270 0 24 24%27%3E%3Cpath d=%27M18 16.1c-.8 0-1.5.3-2 .8L8.9 12.7a3.2 3.2 0 0 0 0-1.4l7-4.1c.5.5 1.2.8 2 .8a3 3 0 1 0-3-3c0 .2 0 .5.1.7L8 9.6a3 3 0 1 0 0 4.8l7.1 4.2c-.1.2-.1.5-.1.7a3 3 0 1 0 3-3.2z%27/%3E%3C/svg%3E");' +
          'mask-image:url("data:image/svg+xml,%3Csvg xmlns=%27http://www.w3.org/2000/svg%27 viewBox=%270 0 24 24%27%3E%3Cpath d=%27M18 16.1c-.8 0-1.5.3-2 .8L8.9 12.7a3.2 3.2 0 0 0 0-1.4l7-4.1c.5.5 1.2.8 2 .8a3 3 0 1 0-3-3c0 .2 0 .5.1.7L8 9.6a3 3 0 1 0 0 4.8l7.1 4.2c-.1.2-.1.5-.1.7a3 3 0 1 0 3-3.2z%27/%3E%3C/svg%3E");}';
        document.head.appendChild(style);
      }
      var btn = document.createElement('button');
      btn.id = 'secondaryShare';
      btn.className = 'toolbarButton labeled';
      btn.type = 'button';
      btn.title = 'Отправить';
      btn.tabIndex = 0;
      var label = document.createElement('span');
      label.textContent = 'Отправить';
      btn.appendChild(label);
      btn.addEventListener('click', function () {
        var menu = document.getElementById('secondaryToolbar');
        if (menu) menu.classList.add('hidden');
        var toggle = document.getElementById('secondaryToolbarToggleButton');
        if (toggle) toggle.setAttribute('aria-expanded', 'false');
        try { Android.shareCurrentPdf(); } catch (e) {}
      });
      printBtn.parentNode.insertBefore(btn, printBtn.nextSibling);
    } catch (e) {}
  }

  function cancelEntryTimer() {
    if (entryTimer) { clearTimeout(entryTimer); entryTimer = null; }
  }

  function slideIn() {
    var c = container();
    if (!c) { transitioning = false; return; }
    // Новая страница въезжает С ПРОТИВОПОЛОЖНОЙ стороны от ухода старой:
    // свайп влево (следующий файл) — справа, свайп вправо — слева.
    // Сначала мгновенно (без анимации) ставим её за нужный край,
    // потом плавно везём на место. Без этого шага страница въезжала
    // с той же стороны, откуда ушла старая (с позиции выезда -100%).
    c.style.transition = 'none';
    c.style.transform = 'translateX(' + (entryDir * 100) + '%)';
    void c.offsetWidth; // сброс, чтобы transition сработал
    c.style.transition = 'transform 240ms ease-out';
    c.style.transform = 'translateX(0)';
    setTimeout(function () { c.style.transition = ''; transitioning = false; }, 280);
  }

  function onPageRendered(evt) {
    try {
      if (!awaitingEntry) return;
      if (!evt || evt.pageNumber !== 1) return;
      awaitingEntry = false;
      cancelEntryTimer();
      slideIn();
    } catch (e) {}
  }

  function floorScale() {
    try {
      var app = window.PDFViewerApplication;
      if (!app || !app.pdfViewer || !app.pdfDocument) return null;
      var pv = app.pdfViewer.getPageView(0);
      if (!pv || !pv.viewport) return null;
      var cont = container();
      if (!cont) return null;
      var cs = app.pdfViewer.currentScale;
      if (!cs || cs <= 0) return null;
      var w1 = pv.viewport.width / cs;
      var h1 = pv.viewport.height / cs;
      if (!w1 || !h1) return null;
      return Math.min(cont.clientWidth / w1, cont.clientHeight / h1);
    } catch (e) { return null; }
  }

  function clamp() {
    try {
      var app = window.PDFViewerApplication;
      if (!app || !app.pdfViewer) return;
      var f = floorScale();
      if (f === null) return;
      if (app.pdfViewer.currentScale < f - 0.02) {
        app.pdfViewer.currentScale = f;
      }
    } catch (e) {}
  }

  var loadedSignalled = false;
  function signalLoaded() {
    // Сообщить MainActivity: PDF.js на этом телефоне работает и
    // документ загружен — упрощённый просмотрщик не нужен.
    if (loadedSignalled) return;
    loadedSignalled = true;
    try { Android.viewerLoaded(); } catch (e) {}
  }

  function ready() {
    try {
      installShareButton();
      var app = window.PDFViewerApplication;
      if (!app || !app.pdfDocument || !app.eventBus) return false;
      signalLoaded();
      app.eventBus.on('documentloaded', signalLoaded);
      app.eventBus.on('scalechanging', function () { setTimeout(clamp, 0); });
      app.eventBus.on('pagesloaded', function () { setTimeout(clamp, 0); });
      app.eventBus.on('pagerendered', onPageRendered);
      app.eventBus.on('rotationchanging', function () { setTimeout(clamp, 300); });
      window.addEventListener('resize', function () { setTimeout(clamp, 0); });
      setTimeout(clamp, 300);
      return true;
    } catch (e) { return false; }
  }

  installShareButton();

  var tries = 0;
  var timer = setInterval(function () {
    tries++;
    if (ready() || tries > 50) { clearInterval(timer); }
  }, 200);

  var sx = 0, sy = 0, st = 0, tracking = false;
  window.addEventListener('touchstart', function (e) {
    if (transitioning) { tracking = false; return; }
    if (e.touches.length !== 1) { tracking = false; return; }
    var t = e.touches[0];
    if (!t.target || !t.target.closest || !t.target.closest('#viewerContainer')) {
      tracking = false; return;
    }
    sx = t.clientX; sy = t.clientY; st = Date.now(); tracking = true;
  }, { passive: true });

  window.addEventListener('touchend', function (e) {
    if (!tracking || transitioning) return;
    tracking = false;
    try {
      if (!window.Android || !Android.isGalleryMode()) return;
      var t = e.changedTouches[0];
      var dx = t.clientX - sx, dy = t.clientY - sy, dt = Date.now() - st;
      if (Math.abs(dx) < 70 || Math.abs(dy) > 60 || dt > 800) return;
      if (window.getSelection && window.getSelection().toString()) return;
      var f = floorScale();
      var app = window.PDFViewerApplication;
      if (f !== null && app && app.pdfViewer && app.pdfViewer.currentScale > f + 0.02) return;
      if (!app || !app.open) return;
      var d = (dx < 0) ? 1 : -1; // 1 — следующий файл, -1 — предыдущий
      transitioning = true;
      entryDir = d;
      var c = container();
      if (c) {
        c.style.transition = 'transform 220ms ease-in';
        c.style.transform = 'translateX(' + (-d * 100) + '%)';
      }
      setTimeout(function () {
        try {
          var name = Android.prepareNextFile(d); // подменяет current.pdf, тост
          if (!name) { // файл подготовить не удалось — вернуть страницу назад
            awaitingEntry = false;
            if (c) { c.style.transition = 'transform 200ms ease-out'; c.style.transform = 'translateX(0)'; }
            setTimeout(function () { if (c) c.style.transition = ''; transitioning = false; }, 220);
            return;
          }
          awaitingEntry = true;
          entryTimer = setTimeout(function () {
            if (!awaitingEntry) return;
            awaitingEntry = false;
            slideIn();
          }, 3000);
          var p = app.open({ url: '/doc.pdf?v=' + Date.now(), originalUrl: name });
          if (p && p.catch) p.catch(function () {
            awaitingEntry = false;
            cancelEntryTimer();
            try { Android.reopenCurrent(); } catch (err2) { slideIn(); }
          });
        } catch (err) {
          awaitingEntry = false;
          cancelEntryTimer();
          try { Android.reopenCurrent(); } catch (err2) {
            transitioning = false;
            if (c) { c.style.transition = ''; c.style.transform = ''; }
          }
        }
      }, 220);
    } catch (err) {}
  }, { passive: true });
})();
