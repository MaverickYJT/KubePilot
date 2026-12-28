package server

import (
	"os"

	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/client-go/kubernetes/fake"
)

type fakeClientsetType = fake.Clientset

func newFakeClientset(objs ...runtime.Object) *fakeClientsetType {
	return fake.NewSimpleClientset(objs...)
}

var osWriteFile = os.WriteFile
