# Authorizing webcam outputs

On a fresh system, `./install.sh --with-webcam` runs the tests and requests administrator authorization to install the allocator. For manual installation after running the tests, use `sudo /usr/bin/python3 -I packaging/install-v4l2-helper.py`.

Check the action with `pkaction --action-id org.cpyshare.control.v4l2.ensure --verbose`. To test it directly from a normal desktop user session, use the following command. This can create an idle loopback output.

```bash
pkexec /usr/local/libexec/cpyshare-control-v4l2 ensure --uid "$(id -u)" --profile allocator-smoke-test --name "Allocator Test"
```

The action requires administrator authentication in an active local session. The installed root-owned launcher runs the allocator in Python isolated mode. The core validates the requesting user against `PKEXEC_UID` and reuses an existing output only when its registry identity matches.

The installer refuses to overwrite an existing privileged component. Existing systems can continue to use an earlier installed helper. The kernel module must already be loaded.
