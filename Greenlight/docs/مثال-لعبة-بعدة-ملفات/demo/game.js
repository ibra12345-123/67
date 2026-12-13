window.__res={};
fetch('data/levels.json').then(function(r){return r.json()}).then(function(j){__res.fetchLevels=j.levels.length});
var x=new XMLHttpRequest();x.open('GET','data/levels.json');x.onload=function(){__res.xhrLevels=JSON.parse(x.responseText).levels.length};x.send();
var im=new Image();im.onload=function(){__res.dynImgW=im.width};im.src='img/sprite.png';
var au=new Audio('sound/hit.wav');__res.audioSrc=au.src.slice(0,20);
document.addEventListener('DOMContentLoaded',function(){var s=document.getElementById('sp');setTimeout(function(){__res.tagImgW=s.naturalWidth;__res.css=getComputedStyle(document.getElementById('hud')).color;__res.bg=getComputedStyle(document.body).backgroundImage.slice(0,14);__res.audioTag=document.getElementById('au').src.slice(0,20);__res.gl=typeof GigenLite;},300)});