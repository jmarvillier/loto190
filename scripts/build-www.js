// Copie la page web (source unique, à la racine) dans www/, que Capacitor embarque dans l'appli.
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const out = path.join(root, 'www');
fs.rmSync(out, { recursive: true, force: true });
fs.mkdirSync(out);
const html = fs.readFileSync(path.join(root, 'index.html'), 'utf8');
const marker = '<!-- capacitor -->';
if (!html.includes(marker)) throw new Error(`Repère ${marker} absent de index.html`);
fs.writeFileSync(path.join(out, 'index.html'), html.replace(marker, '<script src="capacitor.js"></script>'));
fs.copyFileSync(path.join(root, 'node_modules/@capacitor/core/dist/capacitor.js'), path.join(out, 'capacitor.js'));
