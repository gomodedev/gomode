// Publishes the bridge-v3 preparation contract for generic instrumented hosted frontends.
package com.fghbuild.gomode

internal val frontendPreparationFixtureScript =
    """
    (() => {
      const binding = window.goModeFrontendDocument;
      let document = null, token = null, request = 0, scopeID = 0, ready = true, tools = [];
      window.dispatchGoModeVoiceTool = call => {
        if (call.document !== document || call.token !== token || call.scope !== String(scopeID)) return;
        Promise.resolve().then(() => window.executeGoModeVoiceTool(call.name,call.args,{sessionID:call.sessionID})).then(result =>
          gomodeFrontendToolResult.postMessage(JSON.stringify({...call,result})));
      };
      window.cancelGoModeVoiceTool = () => {};
      function publish() {
        if (token === null) return;
        gomodeFrontendReadiness.postMessage(JSON.stringify({document,token,scope:String(scopeID),ready,tools:ready?tools:[]}));
      }
      gomodeAuth.onmessage = event => {
        const value = JSON.parse(event.data);
        if (value.frontendDocument !== document || value.frontendRequest !== String(request)) return;
        token = value.frontendToken;
        publish();
      };
      window.fixtureAuth = encoded => {
        const auth = JSON.parse(encoded), id = String(++request);
        token = null;
        const granting = typeof auth.bearerToken === 'string' || (auth.authChanged && auth.nativeAccess);
        binding.then(value => {
          if (granting && id !== String(request)) return;
          document = value;
          gomodeAuth.postMessage(JSON.stringify({...auth,frontendDocument:document,frontendRequest:id}));
        });
      };
      window.fixtureTools = encoded => { scopeID++; tools = JSON.parse(encoded); publish(); };
      window.fixtureReady = value => { if(ready&&!value)scopeID++; ready = value; publish(); };
    })();
    """.trimIndent()
