@echo off
rem Deletes ONE ModelMesh pod at once (no grace period), for the job kill test:
rem   java loadgen\JobKillTest.java "--kill=deploy\k8s\kill-one-pod.cmd"
setlocal
set POD=
for /f "usebackq delims=" %%p in (`kubectl -n modelmesh get pods --no-headers -o custom-columns^=:metadata.name ^| findstr /b "modelmesh-"`) do (
  if not defined POD set POD=%%p
)
if not defined POD (
  echo no modelmesh pod found
  exit /b 1
)
echo killing pod %POD%
kubectl -n modelmesh delete pod %POD% --grace-period=0 --force
