/* Gov portal JS — sidebar drawer, a11y, prevent double-submit. No framework. */
(function(){
  document.addEventListener('DOMContentLoaded', function(){
    var toggle = document.getElementById('govSidebarToggle');
    var sidebar = document.getElementById('govSidebar');
    var backdrop = document.getElementById('govSidebarBackdrop');
    function isOpen(){ return sidebar && sidebar.classList.contains('is-open'); }
    function open(){
      if(sidebar) sidebar.classList.add('is-open');
      if(backdrop) backdrop.classList.add('is-open');
      if(toggle) toggle.setAttribute('aria-expanded','true');
      document.body.style.overflow='hidden';
      // focus first nav link for keyboard users
      var first = sidebar && sidebar.querySelector('.gov-nav a');
      if(first) try{ first.focus({preventScroll:true}); }catch(e){ first.focus(); }
    }
    function close(){
      if(sidebar) sidebar.classList.remove('is-open');
      if(backdrop) backdrop.classList.remove('is-open');
      if(toggle) toggle.setAttribute('aria-expanded','false');
      document.body.style.overflow='';
      if(toggle && document.activeElement && sidebar && sidebar.contains(document.activeElement)){
        toggle.focus();
      }
    }
    if(toggle){
      toggle.addEventListener('click', function(e){
        e.preventDefault();
        isOpen() ? close() : open();
      });
    }
    if(backdrop){ backdrop.addEventListener('click', close); }
    document.addEventListener('keydown', function(e){
      if(e.key==='Escape' && isOpen()){ e.preventDefault(); close(); }
    });
    // Close drawer on nav click (mobile)
    if(sidebar){
      sidebar.addEventListener('click', function(e){
        var a = e.target.closest('a');
        if(a && window.innerWidth < 992 && isOpen()){ close(); }
      });
    }
    // Prevent double submit — show spinner, re-enable after 8s safety timeout
    document.querySelectorAll('form[data-gov-prevent-double]').forEach(function(f){
      f.addEventListener('submit', function(){
        var btn=f.querySelector('button[type=submit]');
        if(btn && !btn.disabled){
          btn.disabled=true;
          var orig=btn.innerHTML; btn.dataset.orig=orig;
          btn.innerHTML='<span class="gov-spinner" style="display:inline-block;vertical-align:middle;margin-right:6px" aria-hidden="true"></span> Processing…';
          btn.setAttribute('aria-busy','true');
          setTimeout(function(){ btn.disabled=false; btn.innerHTML=orig; btn.removeAttribute('aria-busy'); }, 8000);
        }
      });
    });
  });
})();
