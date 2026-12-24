# The shared auth vocabulary is parsed by Gson out of the engines, search providers and API
# integrations of the schemas, so its fields have to survive R8 in whichever app consumes this
# module.
-keep class com.voxapps.services.AuthDeclaration { *; }
