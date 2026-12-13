// Installed by cpyshare control
import Shell from 'gi://Shell';
import St from 'gi://St';
import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as PanelMenu from 'resource:///org/gnome/shell/ui/panelMenu.js';

export default class CpyshareLauncher extends Extension {
    enable() {
        this._button = new PanelMenu.Button(0.0, 'cpyshare control');
        this._button.add_child(new St.Icon({
            icon_name: 'local.cpyshare.control',
            style_class: 'system-status-icon',
        }));
        this._button.menu.addAction('Open cpyshare control', () => {
            const app = Shell.AppSystem.get_default().lookup_app('local.cpyshare.control.desktop');
            if (app)
                app.activate();
            else
                Main.notify('cpyshare control', 'Reinstall the Linux app to restore its launcher.');
        });
        Main.panel.addToStatusArea(this.uuid, this._button);
    }

    disable() {
        this._button?.destroy();
        this._button = null;
    }
}
