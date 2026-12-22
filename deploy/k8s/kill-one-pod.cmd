@echo off
rem Deletes ONE ModelMesh pod at once (no grace period), for the job kill test:
rem   java loadgen\JobKillTest.java "--kill=deploy\k8s\kill-one-pod.cmd"
for /f "tokens=1" %%p in ('kubectl -n modelmesh get pods -l app.kubernetes.io/name=modelmesh -o name') do (
  echo killing %%p
  kubectl -n modelmesh delete %%p --grace-period=0 --force
  goto :done
)
:done
