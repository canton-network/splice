LocalProject("apps-common") / logLevel := Level.Debug

Global / onLoadMessage := s"DEBUG-CI-ENV CI=${sys.env.get("CI")} GITHUB_ACTIONS=${sys.env.get("GITHUB_ACTIONS")} keys=${sys.env.keys.toList.sorted.mkString(",")}"
