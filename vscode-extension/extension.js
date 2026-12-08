const vscode = require('vscode');
const { execFile } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

function runJarAndSpeak(targetFilePath) {
    const cfg = vscode.workspace.getConfiguration('logAudioSummary');
    const jarPath = cfg.get('jarPath');
    const basePackage = cfg.get('basePackage') || 'com.example.app';
    const onlyErrors = cfg.get('onlyErrors');

    const args = ['-jar', jarPath, '--pkg', basePackage, '--file', targetFilePath];
    if (onlyErrors) {
        args.push('--only-errors');
    }

    execFile('java', args, (err, stdout, stderr) => {
        if (err) {
            vscode.window.showErrorMessage(`Error ejecutando Log Audio Summary: ${stderr || err.message}`);
            return;
        }

        const speechText = (stdout || '').trim();
        if (!speechText) {
            vscode.window.showInformationMessage('No se generó resumen de audio.');
            return;
        }

        if (process.platform === 'darwin') {
            execFile('say', [speechText], (sayErr) => {
                if (sayErr) {
                    vscode.window.showErrorMessage(`Error al reproducir voz: ${sayErr.message}`);
                }
            });
        } else {
            vscode.window.showInformationMessage(speechText);
        }
    });
}

function activate(context) {
    const summarizeActiveFileCmd = vscode.commands.registerCommand(
        'logAudioSummary.summarizeActiveFile',
        () => {
            const editor = vscode.window.activeTextEditor;
            if (!editor) {
                vscode.window.showWarningMessage('Abre o enfoca un archivo de log primero.');
                return;
            }

            runJarAndSpeak(editor.document.uri.fsPath);
        }
    );

    const summarizeSelectionCmd = vscode.commands.registerCommand(
        'logAudioSummary.summarizeSelection',
        () => {
            const editor = vscode.window.activeTextEditor;
            if (!editor) {
                vscode.window.showWarningMessage('Abre o enfoca un editor con texto seleccionado primero.');
                return;
            }

            const selectedText = editor.document.getText(editor.selection).trim();
            if (!selectedText) {
                vscode.window.showWarningMessage('Selecciona un fragmento de log antes de usar este comando.');
                return;
            }

            const tempFile = path.join(os.tmpdir(), `log-audio-selection-${Date.now()}.log`);
            fs.writeFileSync(tempFile, selectedText, 'utf8');

            runJarAndSpeak(tempFile);

            setTimeout(() => {
                fs.unlink(tempFile, () => { });
            }, 15000);
        }
    );

    const summarizeClipboardCmd = vscode.commands.registerCommand(
        'logAudioSummary.summarizeClipboard',
        async () => {
            const clipboardText = (await vscode.env.clipboard.readText() || '').trim();
            if (!clipboardText) {
                vscode.window.showWarningMessage('El portapapeles está vacío. Copia un fragmento de log primero.');
                return;
            }

            const tempFile = path.join(os.tmpdir(), `log-audio-clipboard-${Date.now()}.log`);
            fs.writeFileSync(tempFile, clipboardText, 'utf8');

            runJarAndSpeak(tempFile);

            setTimeout(() => {
                fs.unlink(tempFile, () => { });
            }, 15000);
        }
    );

    context.subscriptions.push(summarizeActiveFileCmd, summarizeSelectionCmd, summarizeClipboardCmd);
}

function deactivate() { }

module.exports = { activate, deactivate };