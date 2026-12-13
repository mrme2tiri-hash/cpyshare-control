// Installed by cpyshare control
const {Shell, St} = imports.gi;
const {main: Main, panelMenu: PanelMenu} = imports.ui;

function init(meta) {
    return new CpyshareLauncher(meta.uuid);
}

class CpyshareLauncher {
    constructor(uuid) {
        this.uuid = uuid;
    }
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
